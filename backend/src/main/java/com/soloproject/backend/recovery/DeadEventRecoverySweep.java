package com.soloproject.backend.recovery;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analysis.forecast.ForecastFallbackReader;
import com.soloproject.backend.analysis.forecast.ForecastInput;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.analysis.forecast.SnapshotSelector;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.RelayMetadata;
import com.soloproject.backend.user.UserRepository;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * DEAD 분석 이벤트 자동 복구 스윕 (P5 5-8). HTTP를 부르지 않는다: 복구 이벤트를 만들기만 하고 실제 분석은 기존 relay가 한다.
 * 각 항목은 따로 짧은 트랜잭션이며 후보는 잠그지 않고 읽은 뒤, 트랜잭션 안에서 잠금을 잡고 조건을 다시 확인한다.
 * <h2>잠금 순서 (relay 저장과 같은 상대 순서)</h2>
 * ⓪ outbox 행(DEAD 이벤트, {@code FOR UPDATE SKIP LOCKED}) → ① users {@code FOR NO KEY UPDATE} → ② 프로필 {@code FOR SHARE}
 * → ④ 복구 행 {@code FOR UPDATE} → ④ 새 이벤트 INSERT·복구 행 UPDATE. 복구 행을 users보다 먼저 잠그는 경로는 없다.
 * 분석 이벤트를 만드는 모든 경로가 users를 먼저 잠근다는 기존 불변 조건({@link PendingAnalysis})도 지킨다.
 * <h2>세 단계</h2>
 * <ol>
 *   <li>발견: 복구 행에 연결되지 않은 DEAD({@link AnalysisIntegrityReader#UNLINKED_DEAD}) → root 행 생성(WAITING·MANUAL) 또는
 *       진행 중 체인의 실패로 반영(WAITING·EXHAUSTED·MANUAL). 계보가 손상되거나 맞지 않으면 그 DEAD를 root로 MANUAL.</li>
 *   <li>복구: 예정 시각이 된 WAITING → 정책(HOLD·MANUAL·AUTO) → 실제 실패 단계의 같은 종류 이벤트를 원래 업무 payload로 INSERT하고
 *       attempt + 1(같은 트랜잭션, 조건부 UPDATE). HOLD는 attempt를 쓰지 않고 예정 시각만 미룬다.</li>
 *   <li>AWAITING_FORECAST 확인: 근거가 있으면 COMPLETED / SUPERSEDED, 선행 조건이 없으면 NOT_APPLICABLE, 아니면 확인용 후속 FORECAST
 *       (root당 최대 2회, 같은 root·attempt 계보) 또는 다음 확인으로 미룬다. 근거 없이 COMPLETED로 바꾸지 않는다.</li>
 * </ol>
 */
@Component
public class DeadEventRecoverySweep {

    private static final Logger log = LoggerFactory.getLogger(DeadEventRecoverySweep.class);

    /** FORECAST가 버려지거나 분석 대기로 건너뛴 뒤 첫 확인까지 */
    public static final Duration AWAIT_FIRST_CHECK = Duration.ofHours(1);
    /** 확인용 후속 요청을 다 쓴 뒤의 확인 간격 (근거가 나중에 생길 수 있다) */
    static final Duration AWAIT_LATE_CHECK = Duration.ofHours(24);
    /** 대기 중인 FORECAST·분석을 기다릴 때 */
    static final Duration AWAIT_RECHECK = Duration.ofMinutes(10);
    public static final int MAX_FORECAST_REQUESTS = 2;

    /**
     * @param failed   항목 트랜잭션이 예외로 롤백된 수 (전체 장애로 멈춘 항목 제외)
     * @param deferred 그중 국소 오류라 예정 시각을 {@link RecoveryPolicy#HOLD_DELAY}만큼 미룬 WAITING·AWAITING 행 수
     * @param aborted  DB 전체 장애로 실행을 멈췄는가
     */
    public record RunResult(int discovered, int started, int held, int manual, int awaitingChecked, int completed,
                            int followUps, int skippedLocked, int failed, int deferred, boolean aborted) {
    }

    /**
     * 항목 실패의 종류 (P5 최종 보완 A, 2026-12-01 사용자 승인). 예외 원인 사슬의 실제 타입·SQLSTATE로만 정한다(메시지는 보지 않는다).
     * <ul>
     *   <li>{@code GLOBAL}: DB 연결을 얻지 못했거나 연결이 끊겼다(연결 획득 실패, SQLSTATE 08xxx·57P01~57P03·53300).
     *       실행을 멈추고 추가 UPDATE를 하지 않는다. 다음 일정에서 다시 시작한다.</li>
     *   <li>{@code CONCURRENT}: 다른 트랜잭션과의 일시적 경쟁(교착 40P01, 직렬화 40001, 잠금 불가 55P03, 조건부 UPDATE 0건).
     *       미루지 않는다: 다음 실행이 바뀐 상태로 다시 본다.</li>
     *   <li>{@code LOCAL}: 그 밖의 항목 오류(제약 위반, 데이터 오류, 예상하지 못한 프로그래밍 오류 등). 상태·사유는 바꾸지 않고
     *       오류로 기록하며, WAITING·AWAITING 행은 예정 시각만 미뤄 같은 후보가 매 실행 맨 앞을 차지하지 않게 한다.</li>
     * </ul>
     */
    public enum FailureKind { GLOBAL, CONCURRENT, LOCAL }

    /** 원인 사슬에서 실패 종류를 정한다 (메시지를 읽지 않는다) */
    public static FailureKind failureKind(Throwable e) {
        boolean concurrent = false;
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.springframework.jdbc.CannotGetJdbcConnectionException
                    || t instanceof org.springframework.transaction.CannotCreateTransactionException
                    || t instanceof java.sql.SQLTransientConnectionException
                    || t instanceof java.sql.SQLNonTransientConnectionException) {
                return FailureKind.GLOBAL;
            }
            if (t instanceof java.sql.SQLException s && s.getSQLState() != null) {
                String st = s.getSQLState();
                if (st.startsWith("08") || st.equals("57P01") || st.equals("57P02") || st.equals("57P03")
                        || st.equals("53300")) {
                    return FailureKind.GLOBAL;
                }
                if (st.equals("40P01") || st.equals("40001") || st.equals("55P03")) {
                    concurrent = true;
                }
            }
            if (t instanceof ConcurrentChangeException) {
                concurrent = true;
            }
        }
        return concurrent ? FailureKind.CONCURRENT : FailureKind.LOCAL;
    }

    /** 원인 사슬의 첫 SQLSTATE (없으면 "-"). 로그에 남겨도 안전한 고정 코드다 */
    public static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.sql.SQLException s && s.getSQLState() != null) {
                return s.getSQLState();
            }
        }
        return "-";
    }

    /** 조건부 상태 전이가 1건이 아니었다: 후보를 읽은 뒤 다른 작업자가 상태를 바꿨다 */
    static final class ConcurrentChangeException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        ConcurrentChangeException(int n) {
            super("recovery state changed concurrently (expected 1 row, got " + n + ")");
        }
    }

    private final JdbcTemplate jdbc;
    private final RecoveryRepository recoveries;
    private final UserRepository users;
    private final OutboxEventRecorder recorder;
    private final OutboxProperties outboxProperties;
    private final AnalysisIntegrityReader integrity;
    private final PendingAnalysis pending;
    private final ForecastFallbackReader snapshots;
    private final LedgerQueries ledger;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Supplier<RecoveryPolicy.Context> context;

    @Autowired
    public DeadEventRecoverySweep(JdbcTemplate jdbc, RecoveryRepository recoveries, UserRepository users,
                                  OutboxEventRecorder recorder, OutboxProperties outboxProperties,
                                  AnalysisIntegrityReader integrity, PendingAnalysis pending,
                                  ForecastFallbackReader snapshots, LedgerQueries ledger, JsonMapper jsonMapper, Clock clock,
                                  PlatformTransactionManager transactionManager, AnalyticsProperties analyticsProperties,
                                  AnalyticsClient analyticsClient) {
        this(jdbc, recoveries, users, recorder, outboxProperties, integrity, pending, snapshots, ledger, jsonMapper, clock,
                transactionManager, () -> new RecoveryPolicy.Context(analyticsProperties.configured(),
                        analyticsClient instanceof HttpAnalyticsClient h
                                && h.circuitBreaker().getState() == CircuitBreaker.State.OPEN));
    }

    /** 테스트용: 실행 조건(설정·서킷)을 직접 준다 */
    public DeadEventRecoverySweep(JdbcTemplate jdbc, RecoveryRepository recoveries, UserRepository users,
                                  OutboxEventRecorder recorder, OutboxProperties outboxProperties,
                                  AnalysisIntegrityReader integrity, PendingAnalysis pending,
                                  ForecastFallbackReader snapshots, LedgerQueries ledger, JsonMapper jsonMapper, Clock clock,
                                  PlatformTransactionManager transactionManager, Supplier<RecoveryPolicy.Context> context) {
        this.jdbc = jdbc;
        this.recoveries = recoveries;
        this.users = users;
        this.recorder = recorder;
        this.outboxProperties = outboxProperties;
        this.integrity = integrity;
        this.pending = pending;
        this.snapshots = snapshots;
        this.ledger = ledger;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
        this.context = context;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 한 번 실행: 발견 → 복구 → AWAITING 확인. 단계마다 처리 상한이 있다 */
    public RunResult runOnce(int discoverLimit, int startLimit, int awaitLimit) {
        return runOnce(discoverLimit, startLimit, awaitLimit, () -> true);
    }

    /** @param timeLeft false가 되면 남은 항목을 다음 실행으로 넘긴다 */
    public RunResult runOnce(int discoverLimit, int startLimit, int awaitLimit, java.util.function.BooleanSupplier timeLeft) {
        int[] c = new int[10];   // 8 = failed, 9 = deferred
        boolean aborted = false;
        List<Long> dead = unlinkedDead(discoverLimit);
        if (dead.isEmpty()) {
            discoverAfter.set(0);
        }
        for (long id : dead) {
            if (!timeLeft.getAsBoolean()) {
                break;
            }
            Outcome o = item(c, "discover", null, id, null, () -> tx.execute(s -> discover(id)));
            if (o == Outcome.ABORT) {
                aborted = true;
                break;
            }
            discoverAfter.set(id);   // 다음 실행은 이 뒤부터 (끝에 닿으면 앞으로 돈다)
        }
        aborted = aborted || dueStep(c, RecoveryRepository.WAITING, "start", startLimit, timeLeft, this::start);
        aborted = aborted || dueStep(c, RecoveryRepository.AWAITING, "confirm", awaitLimit, timeLeft, this::confirm);
        RunResult r = new RunResult(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], c[9], aborted);
        log.info("recovery sweep discovered={} started={} held={} manual={} awaitingChecked={} completed={} followUps={} "
                + "skippedLocked={} failed={} deferred={} aborted={}", r.discovered(), r.started(), r.held(), r.manual(),
                r.awaitingChecked(), r.completed(), r.followUps(), r.skippedLocked(), r.failed(), r.deferred(), aborted);
        return r;
    }

    /** WAITING·AWAITING 한 단계. @return 전체 장애로 멈췄는가 */
    private boolean dueStep(int[] c, String status, String step, int limit, java.util.function.BooleanSupplier timeLeft,
                            java.util.function.Function<UUID, Outcome> work) {
        List<RecoveryRepository.Row> due = recoveries.dueRows(status, now(), limit);
        for (RecoveryRepository.Row seen : due) {
            if (!timeLeft.getAsBoolean()) {
                return false;
            }
            UUID root = seen.rootEventId();
            if (item(c, step, root, seen.currentDeadEventId(), seen, () -> tx.execute(s -> work.apply(root)))
                    == Outcome.ABORT) {
                return true;
            }
        }
        return false;
    }

    enum Outcome { DISCOVERED, STARTED, HELD, MANUAL, AWAIT_CHECKED, COMPLETED, FOLLOW_UP, SKIPPED, NONE, ABORT }

    /**
     * 항목 하나. 실패하면 그 항목의 트랜잭션은 이미 롤백됐다(업무 반영 없음, outbox 처리 실패와 무관). 종류({@link #failureKind})에 따라:
     * 전체 장애는 실행을 멈추고, 일시적 경쟁은 기록만 하고, 국소 오류는 기록하고 WAITING·AWAITING 행이면 예정 시각을 미룬다.
     * 로그에는 단계·root·이벤트 id·내부 사용자 id·예외 타입·SQLSTATE만 남긴다(메시지·payload는 남기지 않는다).
     *
     * @param deadId 발견 단계는 DEAD 행 id, 그 밖은 현재 실패 이벤트 event_id
     * @param seen   후보를 고를 때 읽은 행 (발견 단계는 null)
     */
    private Outcome item(int[] c, String step, UUID root, Object deadId, RecoveryRepository.Row seen,
                         Supplier<Outcome> work) {
        Outcome o;
        try {
            o = work.get();
        } catch (RuntimeException e) {
            FailureKind kind = failureKind(e);
            Long userId = seen == null ? null : seen.userId();
            if (kind == FailureKind.GLOBAL) {
                log.error("recovery sweep stopped by database failure step={} root={} deadEvent={} type={} sqlState={}",
                        step, root, deadId, e.getClass().getSimpleName(), sqlState(e));
                return Outcome.ABORT;
            }
            c[8]++;
            if (kind == FailureKind.CONCURRENT) {
                log.warn("recovery sweep item skipped by concurrent change step={} root={} deadEvent={} user={} type={} "
                        + "sqlState={}", step, root, deadId, userId, e.getClass().getSimpleName(), sqlState(e));
                return Outcome.NONE;
            }
            log.error("recovery sweep item failed step={} root={} deadEvent={} user={} type={} sqlState={}", step, root,
                    deadId, userId, e.getClass().getSimpleName(), sqlState(e));
            if (seen != null) {
                return defer(c, step, seen);
            }
            return Outcome.NONE;
        }
        count(c, o);
        return o;
    }

    /**
     * 국소 오류로 롤백된 WAITING·AWAITING 행의 예정 시각만 {@link RecoveryPolicy#HOLD_DELAY}만큼 미룬다 (별도의 짧은 트랜잭션,
     * ① users → ④ 복구 행). 후보를 읽을 때와 상태·attempt·확인 요청 수·실패·활성 이벤트·AWAITING 버전·예정 시각이 모두 같을 때만
     * 바꾸므로 다른 작업자의 진행(시작·완료·더 늦은 예정 시각)을 덮지 않는다. attempt·확인 요청 수·사유는 바꾸지 않는다.
     */
    private Outcome defer(int[] c, String step, RecoveryRepository.Row seen) {
        try {
            Integer n = tx.execute(s -> {
                users.lockForLedgerUpdate(seen.userId()).orElseThrow(() -> new IllegalStateException("user missing")); // ①
                Instant now = now();
                return recoveries.deferAfterFailure(seen, now.plus(RecoveryPolicy.HOLD_DELAY), now);              // ④
            });
            if (n != null && n == 1) {
                c[9]++;
            }
            return Outcome.NONE;
        } catch (RuntimeException e) {
            if (failureKind(e) == FailureKind.GLOBAL) {
                log.error("recovery sweep stopped by database failure step={}-defer root={} type={} sqlState={}", step,
                        seen.rootEventId(), e.getClass().getSimpleName(), sqlState(e));
                return Outcome.ABORT;
            }
            log.warn("recovery sweep defer failed step={} root={} user={} type={} sqlState={}", step, seen.rootEventId(),
                    seen.userId(), e.getClass().getSimpleName(), sqlState(e));
            return Outcome.NONE;
        }
    }

    private static void count(int[] c, Outcome o) {
        switch (o == null ? Outcome.NONE : o) {
            case DISCOVERED -> c[0]++;
            case STARTED -> c[1]++;
            case HELD -> c[2]++;
            case MANUAL -> c[3]++;
            case AWAIT_CHECKED -> c[4]++;
            case COMPLETED -> {
                c[4]++;
                c[5]++;
            }
            case FOLLOW_UP -> {
                c[4]++;
                c[6]++;
            }
            case SKIPPED -> c[7]++;
            case NONE, ABORT -> { }
        }
    }

    // ================================================================== 1. 발견

    /**
     * 발견 후보 순환 (P5 최종 보완 A): 이 JVM이 마지막으로 본 id 뒤부터 id keyset으로 읽고, 끝에 닿으면 앞에서부터 남은 몫을 채운다
     * (한 실행에 한 번 이상 같은 id를 보지 않는다). 계속 실패하는 DEAD가 앞쪽에 상한만큼 있어도 다음 실행은 그 뒤를 본다.
     * 위치는 메모리에만 있다: 재시작하면 맨 앞에서 다시 시작하고, 인스턴스마다 따로 돈다(같은 후보를 함께 보면 기존
     * {@code FOR UPDATE SKIP LOCKED}·잠금 후 재확인이 한 번만 반영되게 한다).
     */
    private final java.util.concurrent.atomic.AtomicLong discoverAfter = new java.util.concurrent.atomic.AtomicLong();

    List<Long> unlinkedDead(int limit) {
        long after = discoverAfter.get();
        List<Long> ids = new ArrayList<>(jdbc.queryForList("SELECT d.id FROM outbox_events d WHERE "
                + AnalysisIntegrityReader.UNLINKED_DEAD + " AND d.id > ? ORDER BY d.id LIMIT ?", Long.class, after, limit));
        if (ids.size() < limit && after > 0) {
            ids.addAll(jdbc.queryForList("SELECT d.id FROM outbox_events d WHERE " + AnalysisIntegrityReader.UNLINKED_DEAD
                    + " AND d.id <= ? ORDER BY d.id LIMIT ?", Long.class, after, limit - ids.size()));
        }
        return ids;
    }

    private record Dead(long id, UUID eventId, long userId, OutboxEventType type, String aggregateType, long aggregateId,
                        JsonNode payload, String lastError, Instant deadAt) {
    }

    /** ⓪ DEAD 행 잠금 (이미 잠겨 있으면 건너뛴다: 다른 스윕이 처리 중) */
    private Optional<Dead> lockDead(String where, Object key) {
        return jdbc.query("SELECT id, event_id, user_id, event_type, aggregate_type, aggregate_id, payload::text, last_error, "
                + "dead_at FROM outbox_events WHERE " + where + " AND status = 'DEAD' FOR UPDATE SKIP LOCKED", (rs, n) -> {
                    OffsetDateTime d = rs.getObject(9, OffsetDateTime.class);
                    return new Dead(rs.getLong(1), rs.getObject(2, UUID.class), rs.getLong(3),
                            OutboxEventType.valueOf(rs.getString(4)), rs.getString(5), rs.getLong(6),
                            jsonMapper.readTree(rs.getString(7)), rs.getString(8), d == null ? null : d.toInstant());
                }, key).stream().findFirst();
    }

    private Outcome discover(long id) {
        Optional<Dead> found = lockDead("id = ?", id);                                                        // ⓪
        if (found.isEmpty()) {
            return Outcome.SKIPPED;
        }
        Dead d = found.get();
        users.lockForLedgerUpdate(d.userId()).orElseThrow(() -> new IllegalStateException("user missing"));   // ①
        if (jdbc.queryForObject("SELECT count(*) FROM outbox_events d WHERE d.id = ? AND "
                + AnalysisIntegrityReader.UNLINKED_DEAD, Integer.class, id) == 0) {
            return Outcome.NONE;   // 잠금을 기다리는 동안 다른 스윕이 연결했다
        }
        Instant now = now();
        Instant failedAt = d.deadAt() != null ? d.deadAt() : now;
        String source = d.deadAt() != null ? "RECORDED" : "DISCOVERED";
        RecoveryPolicy.Decision decision = RecoveryPolicy.classify(d.lastError());
        RelayMetadata meta;
        try {
            meta = RelayMetadata.parse(d.payload(), outboxProperties.maxReschedules());
        } catch (RelayMetadata.InvalidException e) {
            return ownRoot(d, failedAt, source, new RecoveryPolicy.Decision(RecoveryPolicy.Kind.MANUAL,
                    "RECOVERY_LINEAGE_INVALID"), now);
        }
        if (meta.recovery() == null) {
            return ownRoot(d, failedAt, source, decision, now);                                              // 새 root
        }
        Optional<RecoveryRepository.Row> row = recoveries.lock(meta.recovery().rootDeadEventId());           // ④
        if (row.isEmpty() || row.get().userId() != d.userId()) {
            return ownRoot(d, failedAt, source, new RecoveryPolicy.Decision(RecoveryPolicy.Kind.MANUAL,
                    "RECOVERY_LINEAGE_INVALID"), now);
        }
        RecoveryRepository.Row r = row.get();
        if (!RecoveryRepository.IN_PROGRESS.equals(r.status()) || !d.eventId().equals(r.activeEventId())) {
            // 이 root의 지금 활성 이벤트가 아니다(오래된 계보·손상): root 상태는 건드리지 않고 이 DEAD만 따로 MANUAL로 남긴다
            return ownRoot(d, failedAt, source, new RecoveryPolicy.Decision(RecoveryPolicy.Kind.MANUAL,
                    "RECOVERY_LINEAGE_STALE"), now);
        }
        if (r.attempt() != meta.recovery().attempt()) {
            // 활성 이벤트 자체가 죽었지만 메타데이터의 attempt가 다르다: 그 root를 수동 확인 대상으로 (멈춘 IN_PROGRESS를 남기지 않는다)
            decision = new RecoveryPolicy.Decision(RecoveryPolicy.Kind.MANUAL, "RECOVERY_LINEAGE_MISMATCH");
        }
        // 진행 중인 복구 체인의 활성 이벤트가 실제로 다시 실패했다 (후속 단계 실패 포함): 새 root를 만들지 않는다
        int n;
        Outcome out;
        if (decision.kind() == RecoveryPolicy.Kind.MANUAL) {
            n = recoveries.chainFailedTerminal(r.rootEventId(), d.eventId(), d.type(), RecoveryRepository.MANUAL,
                    decision.reason(), now);
            out = Outcome.MANUAL;
        } else if (r.attempt() >= RecoveryPolicy.MAX_ATTEMPTS) {
            n = recoveries.chainFailedTerminal(r.rootEventId(), d.eventId(), d.type(), RecoveryRepository.EXHAUSTED,
                    "ATTEMPTS_EXHAUSTED", now);
            out = Outcome.MANUAL;
        } else {
            n = recoveries.chainFailedWaiting(r.rootEventId(), d.eventId(), d.type(),
                    RecoveryPolicy.nextAttemptAt(r.attempt(), failedAt), now);
            out = Outcome.DISCOVERED;
        }
        requireOne(n);
        log.warn("recovery chain failed root={} attempt={} stage={} code={}", r.rootEventId(), r.attempt(), d.type(),
                code(d.lastError()));
        return out;
    }

    private Outcome ownRoot(Dead d, Instant failedAt, String source, RecoveryPolicy.Decision decision, Instant now) {
        if (decision.kind() == RecoveryPolicy.Kind.MANUAL) {
            requireOne(recoveries.insertManual(d.eventId(), d.userId(), d.type(), failedAt, source, decision.reason(), now));
            log.warn("recovery root needs manual action root={} stage={} reason={}", d.eventId(), d.type(),
                    decision.reason());
            return Outcome.MANUAL;
        }
        requireOne(recoveries.insertWaiting(d.eventId(), d.userId(), d.type(), failedAt, source,
                RecoveryPolicy.nextAttemptAt(0, failedAt), now));
        log.info("recovery root registered root={} stage={} code={} source={}", d.eventId(), d.type(), code(d.lastError()),
                source);
        return Outcome.DISCOVERED;
    }

    // ================================================================== 2. 복구 이벤트 생성

    private Outcome start(UUID root) {
        Optional<RecoveryRepository.Row> peek = recoveries.find(root);
        if (peek.isEmpty() || !RecoveryRepository.WAITING.equals(peek.get().status())) {
            return Outcome.NONE;
        }
        Optional<Dead> found = lockDead("event_id = ?", peek.get().currentDeadEventId());                       // ⓪
        if (found.isEmpty()) {
            return Outcome.SKIPPED;
        }
        Dead d = found.get();
        users.lockForLedgerUpdate(d.userId()).orElseThrow(() -> new IllegalStateException("user missing"));      // ①
        RecoveryRepository.Row r = recoveries.lock(root).orElse(null);                                          // ④
        Instant now = now();
        if (r == null || !RecoveryRepository.WAITING.equals(r.status()) || r.nextAttemptAt().isAfter(now)
                || !r.currentDeadEventId().equals(d.eventId()) || r.userId() != d.userId()) {
            return Outcome.NONE;   // 후보를 읽은 뒤 상태가 바뀌었다
        }
        if (r.attempt() >= RecoveryPolicy.MAX_ATTEMPTS) {
            requireOne(recoveries.toManual(root, RecoveryRepository.WAITING, "ATTEMPTS_EXHAUSTED", now));
            return Outcome.MANUAL;
        }
        RecoveryPolicy.Decision decision = RecoveryPolicy.evaluate(d.lastError(), context.get());
        switch (decision.kind()) {
            case HOLD -> {
                requireOne(recoveries.postpone(root, RecoveryRepository.WAITING, now.plus(RecoveryPolicy.HOLD_DELAY), now));
                log.info("recovery held root={} reason={}", root, decision.reason());
                return Outcome.HELD;
            }
            case MANUAL -> {
                requireOne(recoveries.toManual(root, RecoveryRepository.WAITING, decision.reason(), now));
                return Outcome.MANUAL;
            }
            case AUTO -> { }
        }
        RelayMetadata deadMeta;
        try {
            deadMeta = RelayMetadata.parse(d.payload(), outboxProperties.maxReschedules());
        } catch (RelayMetadata.InvalidException e) {
            requireOne(recoveries.toManual(root, RecoveryRepository.WAITING, "RECOVERY_LINEAGE_INVALID", now));
            return Outcome.MANUAL;
        }
        int attempt = r.attempt() + 1;
        RelayMetadata meta = new RelayMetadata(0, null, deadMeta.parentEventId(),
                new RelayMetadata.Recovery(root, d.eventId(), attempt));
        UUID created = recorder.record(d.userId(), d.aggregateType(), d.aggregateId(), d.type(),
                meta.merge(d.payload()));                                                                       // ④
        requireOne(recoveries.start(root, r.attempt(), created, d.type(), now));                                // ④
        log.info("recovery started root={} attempt={} stage={} event={}", root, attempt, d.type(), created);
        return Outcome.STARTED;
    }

    // ================================================================== 3. AWAITING_FORECAST 확인

    private record Profile(long version, LocalDate balanceAsOf) {
    }

    private Outcome confirm(UUID root) {
        Optional<RecoveryRepository.Row> peek = recoveries.find(root);
        if (peek.isEmpty() || !RecoveryRepository.AWAITING.equals(peek.get().status())) {
            return Outcome.NONE;
        }
        long userId = peek.get().userId();
        users.lockForLedgerUpdate(userId).orElseThrow(() -> new IllegalStateException("user missing"));          // ①
        Profile profile = jdbc.query("SELECT version, balance_as_of FROM financial_profiles WHERE user_id = ? FOR SHARE",
                (rs, n) -> new Profile(rs.getLong(1), rs.getObject(2, LocalDate.class)), userId)
                .stream().findFirst().orElse(null);                                                              // ②
        RecoveryRepository.Row r = recoveries.lock(root).orElse(null);                                          // ④
        Instant now = now();
        if (r == null || !RecoveryRepository.AWAITING.equals(r.status()) || r.nextAttemptAt().isAfter(now)) {
            return Outcome.NONE;
        }
        Instant recovered = r.rootStage() == OutboxEventType.ForecastRequested ? now : null;
        if (profile == null) {
            requireOne(recoveries.completeFromAwaiting(root, "NOT_APPLICABLE", null, now));
            return Outcome.COMPLETED;
        }
        ForecastInput.Period basis = ForecastInput.Period.of(profile.balanceAsOf(), 0);
        if (ledger.observedDays(userId, basis.basisStart(), basis.basisEnd()) < 30) {
            requireOne(recoveries.completeFromAwaiting(root, "NOT_APPLICABLE", null, now));
            return Outcome.COMPLETED;
        }
        if (pending.exists(userId) || forecastQueued(userId) || integrity.state(userId).analysisUnresolved()) {
            // 지금 근거를 판단할 수 없다(분석·예측 대기 또는 다른 미해결 분석): 다음 확인으로 미룬다
            requireOne(recoveries.postpone(root, RecoveryRepository.AWAITING, now.plus(AWAIT_RECHECK), now));
            return Outcome.AWAIT_CHECKED;
        }
        long[] v = jdbc.queryForObject("SELECT ledger_version, analysis_version FROM users WHERE id = ?",
                (rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)}, userId);
        ForecastView.DataVersions current = new ForecastView.DataVersions(v[0], v[1], profile.version());
        if (evidence(r, userId, profile, current, now)) {
            requireOne(recoveries.completeFromAwaiting(root, "SUPERSEDED", recovered, now));
            log.info("recovery completed by verified snapshot root={}", root);
            return Outcome.COMPLETED;
        }
        if (r.forecastRequests() >= MAX_FORECAST_REQUESTS) {
            requireOne(recoveries.postpone(root, RecoveryRepository.AWAITING, now.plus(AWAIT_LATE_CHECK), now));
            return Outcome.AWAIT_CHECKED;
        }
        // 확인용 후속 FORECAST: 같은 root·attempt·현재 실패 이벤트 계보 (attempt를 새로 만들지 않는다)
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("trigger", "SAFETY_BATCH");
        payload.put("reason", "RECOVERY_CONFIRMATION");
        payload.put("target_month", YearMonth.from(profile.balanceAsOf()).toString());
        payload.put("as_of_date", profile.balanceAsOf().toString());
        payload.put("ledger_version", current.ledger());
        payload.put("analysis_version", current.analysis());
        payload.put("profile_version", current.profile());
        RelayMetadata meta = new RelayMetadata(0, null, null,
                new RelayMetadata.Recovery(root, r.currentDeadEventId(), r.attempt()));
        payload.put(RelayMetadata.KEY, meta.toMap());
        UUID created = recorder.record(userId, "FINANCIAL_PROFILE", userId, OutboxEventType.ForecastRequested, payload);
        requireOne(recoveries.followUp(root, r.forecastRequests(), created, now));
        log.info("recovery forecast confirmation requested root={} request={}", root, r.forecastRequests() + 1);
        return Outcome.FOLLOW_UP;
    }

    /**
     * 완료 근거: 지금 프로필의 대상 월·기준일과 같은 스냅샷이, AWAITING이 된 뒤에 만들어졌고, 5-7 폴백 유효성(V4 값·35일·미래 아님·
     * 버전이 지금보다 크지 않음·값 범위)을 통과하며, 세 버전이 각각 AWAITING 때 기록한 값 이상이고 지금 버전과 같다.
     * 호출 전에 미처리 분석·대기 FORECAST·미해결 분석이 없음을 확인한다({@link #confirm}).
     */
    private boolean evidence(RecoveryRepository.Row r, long userId, Profile profile, ForecastView.DataVersions current,
                             Instant now) {
        YearMonth month = YearMonth.from(profile.balanceAsOf());
        List<SnapshotSelector.Candidate> same = new ArrayList<>();
        for (SnapshotSelector.Candidate c : snapshots.snapshots(userId, month)) {
            if (YearMonth.from(c.targetMonth()).equals(month)) {
                same.add(c);
            }
        }
        SnapshotSelector.Selection sel = SnapshotSelector.select(same, month, current, now);
        if (sel.chosen() == null) {
            return false;
        }
        SnapshotSelector.Candidate s = sel.chosen().row();
        // AWAITING 때 버전 이상이어도 지금 버전보다 오래된 스냅샷은 최신 완료 근거가 아니다 (5-8 보완: 세 버전 모두 지금과 같아야 한다)
        return s.asOfDate().equals(profile.balanceAsOf()) && s.generatedAt().isAfter(r.awaitingSince())
                && s.ledgerVersion() >= r.awaitLedger() && s.analysisVersion() >= r.awaitAnalysis()
                && s.profileVersion() >= r.awaitProfile()
                && s.ledgerVersion() == current.ledger() && s.analysisVersion() == current.analysis()
                && s.profileVersion() == current.profile();
    }

    private boolean forecastQueued(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_events WHERE user_id = ? AND event_type = 'ForecastRequested'
                                  AND status IN ('PENDING', 'PROCESSING'))""", Boolean.class, userId));
    }

    private static String code(String lastError) {
        return lastError == null ? "NONE" : lastError.split(":", 2)[0];
    }

    private static void requireOne(int n) {
        if (n != 1) {
            throw new ConcurrentChangeException(n);
        }
    }
}
