package com.soloproject.backend.outbox;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox relay 오케스트레이터 (SPEC §3.C, SCHEMA §7, AGENTS §2, P5 5-3). 이 클래스 자체에는 트랜잭션이 없고,
 * 단계마다 {@link TransactionTemplate}으로 경계를 명시한다(같은 클래스 안 호출로 트랜잭션이 빠지는 문제가 없다).
 * <ol>
 *   <li><b>선점</b>(짧은 트랜잭션, 바로 커밋): {@link OutboxRepository#claim}. 처리 직전에 1건만.</li>
 *   <li><b>실행</b>: prepare(읽기 전용 트랜잭션) → call(트랜잭션 없음, HTTP) → 저장 직전 연장.</li>
 *   <li><b>저장</b>(한 트랜잭션): ⓪ 행 잠금·소유 확인 → apply → 다음·재예약 이벤트 → PUBLISHED(유효성 재확인). 실패하면 전부 롤백.</li>
 *   <li><b>실패 기록</b>(롤백 뒤 별도 트랜잭션): 같은 토큰일 때만 retry_count·상태·next_retry_at·last_error. 이것도 실패하면
 *       PROCESSING으로 남고 선점 만료 → 재선점 경로로 복구된다.</li>
 * </ol>
 * 같은 이벤트의 외부 작업은 선점 만료 때문에 두 번 실행될 수 있다(at-least-once). 결과 반영은 토큰 확인으로 한 번만 된다.
 * 로그에는 이벤트 id·종류·결과 코드만 남기고 페이로드를 남기지 않는다.
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /** 각 단계가 기록할 수 있는 다음 단계 (SPEC §3.0: 일직선, 거꾸로 가지 않음, FORECAST는 없음) */
    private static final Map<OutboxEventType, OutboxEventType> NEXT_STAGE = Map.of(
            OutboxEventType.ClassificationRequested, OutboxEventType.AnomalyCheckRequested,
            OutboxEventType.AnomalyCheckRequested, OutboxEventType.ForecastRequested);

    /** 이벤트 하나의 처리 결과 (테스트·로그용) */
    public enum Result {
        /** 저장·PUBLISHED 커밋 (Completed·Skipped·Discarded·Reschedule) */
        PUBLISHED,
        /** 실패를 기록함 (PENDING 또는 DEAD) */
        FAILED,
        /** 서킷 차단으로 반납 (실패 아님) */
        RELEASED,
        /** 다른 작업자가 가져갔거나 끝남. 아무것도 바꾸지 않음 */
        LOST,
        /** 실패 기록까지 실패. PROCESSING으로 남아 선점 만료 후 재선점된다 */
        FAILURE_NOT_RECORDED
    }

    /** polling 한 번의 결과 */
    public record TickResult(int processed, int deadOnReclaim, boolean stoppedByCircuit, List<Result> results) {
    }

    private final OutboxRepository repository;
    private final OutboxEventRecorder recorder;
    private final OutboxFailurePolicy policy;
    private final OutboxProperties properties;
    private final Map<OutboxEventType, StageHandler<?, ?>> handlers;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    private final RecoveryOutcomeSink recoverySink;

    /** 복구 상태를 기록하지 않는 구성 (5-8 이전 테스트용). 운영 빈은 아래 생성자로 실제 기록기를 받는다 */
    public OutboxRelay(OutboxRepository repository, OutboxEventRecorder recorder, OutboxFailurePolicy policy,
                       OutboxProperties properties, List<? extends StageHandler<?, ?>> handlers,
                       PlatformTransactionManager transactionManager) {
        this(repository, recorder, policy, properties, handlers, transactionManager, RecoveryOutcomeSink.NONE);
    }

    public OutboxRelay(OutboxRepository repository, OutboxEventRecorder recorder, OutboxFailurePolicy policy,
                       OutboxProperties properties, List<? extends StageHandler<?, ?>> handlers,
                       PlatformTransactionManager transactionManager, RecoveryOutcomeSink recoverySink) {
        this.recoverySink = java.util.Objects.requireNonNull(recoverySink, "recoverySink");
        this.repository = repository;
        this.recorder = recorder;
        this.policy = policy;
        this.properties = properties;
        Map<OutboxEventType, StageHandler<?, ?>> byType = new EnumMap<>(OutboxEventType.class);
        for (StageHandler<?, ?> h : handlers) {
            if (byType.putIfAbsent(h.type(), h) != null) {
                // 조용히 덮어쓰지 않는다
                throw new IllegalStateException("duplicate StageHandler for " + h.type());
            }
        }
        this.handlers = Collections.unmodifiableMap(byType);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** 처리기가 있는 종류 (이 종류만 선점한다) */
    public Set<OutboxEventType> supportedTypes() {
        return handlers.keySet();
    }

    // ================================================================== polling 한 번

    /**
     * 최대 maxPerTick건을 하나씩 선점해 처리한다. 처리할 것이 없거나 서킷 차단으로 반납하면 멈춘다.
     * 트랜잭션 안에서 부르면 안 된다.
     */
    /** 테스트·모니터용: 주입된 복구 기록기 */
    RecoveryOutcomeSink recoverySink() {
        return recoverySink;
    }

    public TickResult runOnce() {
        requireNoTransaction("runOnce");
        int processed = 0;
        int dead = 0;
        boolean circuit = false;
        List<Result> results = new java.util.ArrayList<>();
        for (int i = 0; i < properties.maxPerTick(); i++) {
            OutboxRepository.ClaimResult claim = writeTx.execute(s -> repository.claim(handlers.keySet(),
                    properties.lease(), properties.maxFailures()));
            if (claim instanceof OutboxRepository.Empty || claim == null) {
                break;
            }
            if (claim instanceof OutboxRepository.DeadOnReclaim d) {
                dead++;
                log.warn("outbox event dead on reclaim id={} eventId={} retryCount={} code={}", d.id(), d.eventId(),
                        d.retryCount(), OutboxErrorCode.LEASE_EXPIRED_LIMIT);
                continue;
            }
            ClaimedEvent event = ((OutboxRepository.Claimed) claim).event();
            Result r = process(event);
            processed++;
            results.add(r);
            if (r == Result.RELEASED) {
                circuit = true;   // 서킷이 열려 있으면 이번 polling에서 더 선점하지 않는다
                break;
            }
        }
        return new TickResult(processed, dead, circuit, List.copyOf(results));
    }

    // ================================================================== 이벤트 하나

    /** 선점한 이벤트 하나를 처리한다 (테스트가 선점 경쟁을 재현할 때 직접 부른다) */
    public Result process(ClaimedEvent event) {
        requireNoTransaction("process");
        RelayMetadata meta;
        try {
            meta = RelayMetadata.parse(event.payload(), properties.maxReschedules());
        } catch (RelayMetadata.InvalidException e) {
            return fail(event, new StageFailure(OutboxErrorCode.RELAY_METADATA_INVALID, e.getMessage()));
        }
        StageHandler<?, ?> handler = handlers.get(event.eventType());
        if (handler == null) {
            // 선점 SQL이 지원 종류만 고르므로 생기지 않는다. 생기면 성공으로 보지 않는다
            return fail(event, new StageFailure(OutboxErrorCode.UNEXPECTED_ERROR, "NO_HANDLER"));
        }
        try {
            return run(event, meta, handler);
        } catch (StageHandler.LeaseLostException e) {
            log.info("outbox lease lost id={} type={}", event.id(), event.eventType());
            return Result.LOST;
        } catch (RuntimeException e) {
            return fail(event, e);
        }
    }

    @SuppressWarnings("unchecked")
    private <P, R> Result run(ClaimedEvent event, RelayMetadata meta, StageHandler<?, ?> raw) {
        StageHandler<P, R> handler = (StageHandler<P, R>) raw;
        P input = readTx.execute(s -> handler.prepare(event));
        requireNoTransaction("call");
        R result = handler.call(event, input, () -> extendOrThrow(event));
        extendOrThrow(event);   // 저장 직전 연장: 저장 트랜잭션 동안 선점이 남아 있게 한다
        StageOutcome outcome = writeTx.execute(s -> save(event, meta, handler, input, result));
        log.info("outbox event published id={} type={} outcome={}", event.id(), event.eventType(),
                outcome == null ? "null" : outcome.getClass().getSimpleName());
        return Result.PUBLISHED;
    }

    private <P, R> StageOutcome save(ClaimedEvent event, RelayMetadata meta, StageHandler<P, R> handler, P input,
                                     R result) {
        switch (repository.lockForSave(event)) {                                                     // ⓪
            case LOST -> throw new StageHandler.LeaseLostException(event.id());
            case EXPIRED -> throw expired(event, "before save");
            case VALID -> { }
        }
        StageOutcome outcome = handler.apply(event, input, result);                                  // ①~③
        if (outcome == null) {
            throw new StageFailure(OutboxErrorCode.UNEXPECTED_ERROR, "NULL_OUTCOME");
        }
        UUID newEventId = switch (outcome) {                                                          // ④
            case StageOutcome.Completed c -> c.next().map(next -> recordNext(event, meta, next)).orElse(null);
            case StageOutcome.Reschedule r -> reschedule(event, meta, r);
            case StageOutcome.Skipped s -> {
                log.info("outbox stage skipped id={} reason={}", event.id(), s.reason());
                yield null;
            }
            case StageOutcome.Discarded d -> {
                log.info("outbox stage discarded id={} reason={}", event.id(), d.reason());
                yield null;
            }
        };
        recoverySink.record(event, meta, outcome, newEventId);                                        // ④ 복구 상태 (5-8)
        if (repository.publish(event) != 1) {
            // 행은 이 트랜잭션이 잠갔으므로 토큰은 그대로다. 남은 이유는 저장 중 선점 만료 → 전부 롤백
            throw expired(event, "at publish");
        }
        return outcome;
    }

    /** 만료: 상한(선점 시각 + leaseCap)에 닿아 만료됐으면 LEASE_CAP_EXCEEDED, 아니면 LEASE_EXPIRED (D1) */
    private StageFailure expired(ClaimedEvent event, String where) {
        boolean atCap = !repository.now().isBefore(event.claimedAt().plus(properties.leaseCap()));
        return atCap ? new StageFailure(OutboxErrorCode.LEASE_CAP_EXCEEDED, where)
                : new StageFailure(OutboxErrorCode.LEASE_EXPIRED, where);
    }

    private UUID recordNext(ClaimedEvent event, RelayMetadata meta, StageOutcome.NextEvent next) {
        OutboxEventType allowed = NEXT_STAGE.get(event.eventType());
        if (allowed == null || allowed != next.type()) {
            throw new StageFailure(OutboxErrorCode.UNEXPECTED_ERROR, "INVALID_NEXT_STAGE");
        }
        Map<String, Object> payload = new LinkedHashMap<>(next.payload());
        Map<String, Object> relay = meta.forNextStage(event.eventId()).toMap();
        if (relay != null) {
            payload.put(RelayMetadata.KEY, relay);
        }
        return recorder.record(event.userId(), next.aggregateType(), next.aggregateId(), next.type(), payload);
    }

    private UUID reschedule(ClaimedEvent event, RelayMetadata meta, StageOutcome.Reschedule r) {
        if (meta.rescheduleCount() >= properties.maxReschedules()) {
            // 이 트랜잭션은 롤백되고 실패 트랜잭션이 DEAD(VERSION_MISMATCH_LIMIT)로 기록한다
            throw new StageFailure(OutboxErrorCode.VERSION_MISMATCH_LIMIT, r.reason());
        }
        UUID id = recorder.record(event.userId(), event.aggregateType(), event.aggregateId(), event.eventType(),
                meta.forReschedule(event.eventId()).merge(event.payload()));
        log.info("outbox stage rescheduled id={} type={} reason={} count={}", event.id(), event.eventType(), r.reason(),
                meta.rescheduleCount() + 1);
        return id;
    }

    private void extendOrThrow(ClaimedEvent event) {
        OutboxRepository.ExtendResult r = writeTx.execute(s -> repository.extend(event, properties.lease(),
                properties.leaseCap()));
        if (r == OutboxRepository.ExtendResult.EXTENDED) {
            return;
        }
        if (r == OutboxRepository.ExtendResult.CAP_REACHED) {
            throw new StageFailure(OutboxErrorCode.LEASE_CAP_EXCEEDED);
        }
        if (r == OutboxRepository.ExtendResult.EXPIRED) {
            throw new StageFailure(OutboxErrorCode.LEASE_EXPIRED, "on extend");
        }
        throw new StageHandler.LeaseLostException(event.id());
    }

    // ================================================================== 실패 기록

    private Result fail(ClaimedEvent event, Throwable failure) {
        OutboxFailurePolicy.Decision decision = policy.classify(failure);
        try {
            Boolean changed = writeTx.execute(s -> switch (decision) {
                case OutboxFailurePolicy.Release rel -> repository.release(event, rel);
                case OutboxFailurePolicy.Fail f -> repository.recordFailure(event, policy, f);
            });
            if (!Boolean.TRUE.equals(changed)) {
                log.info("outbox failure not recorded (lease lost) id={} type={}", event.id(), event.eventType());
                return Result.LOST;
            }
            if (decision instanceof OutboxFailurePolicy.Release rel) {
                log.warn("outbox event released id={} type={} code={}", event.id(), event.eventType(), rel.lastError());
                return Result.RELEASED;
            }
            OutboxFailurePolicy.Fail f = (OutboxFailurePolicy.Fail) decision;
            log.warn("outbox event failed id={} type={} code={}", event.id(), event.eventType(), f.lastError());
            return Result.FAILED;
        } catch (RuntimeException e) {
            log.error("outbox failure record failed id={} type={} cause={}", event.id(), event.eventType(),
                    e.getClass().getSimpleName());
            return Result.FAILURE_NOT_RECORDED;
        }
    }

    private static void requireNoTransaction(String where) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("OutboxRelay." + where + " must run outside a database transaction");
        }
    }
}
