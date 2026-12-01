package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;
import com.soloproject.backend.recovery.RecoveryPolicy;
import com.soloproject.backend.recovery.RecoveryRepository;

/**
 * P5 최종 보완 A (2026-12-01 사용자 승인): 복구 스윕의 반복 실패 후보 기아 방지. 실제 PostgreSQL(테스트 전용 DB) 트랜잭션으로 본다.
 * <p>
 * <b>예방적 장애 주입 검증이다.</b> 정상 흐름에서 같은 후보가 계속 예외를 내는 경로는 관측되지 않았다(사전 검토 A). 그래서 반복 실패는
 * 실제 SQL을 실행한 <b>뒤</b> 예외를 던지는 테스트용 기록기·저장소로 만들고(실제 롤백 확인), DB 전체 장애는 실제 PostgreSQL을 멈추지
 * 않고 트랜잭션 시작 실패를 주입해 만든다. 조건부 연기와 다른 작업자의 상태 변경 경쟁은 주입 없이 실제 users 잠금 대기로 만든다.
 */
class RecoveryStarvationIntegrationTest extends RecoveryTestSupport {

    private final Set<Long> poisoned = ConcurrentHashMap.newKeySet();
    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        poisoned.clear();
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ 주입 도구

    /** 실제 INSERT를 한 뒤 독살된 사용자면 예외 (국소 오류: 제약 위반 종류). 항목 트랜잭션 롤백으로 INSERT도 사라져야 한다 */
    private OutboxEventRecorder poisonRecorder() {
        return new OutboxEventRecorder(jdbcTemplate, jsonMapper, clock) {
            @Override
            public UUID record(long userId, String aggregateType, long aggregateId, OutboxEventType type,
                               Map<String, ?> payload) {
                UUID id = super.record(userId, aggregateType, aggregateId, type, payload);
                if (poisoned.contains(userId)) {
                    throw new DataIntegrityViolationException("injected after insert");
                }
                return id;
            }
        };
    }

    /** 발견 단계용: 실제 복구 행 INSERT 뒤 예외 */
    private RecoveryRepository poisonRepository() {
        return new RecoveryRepository(jdbcTemplate) {
            @Override
            public int insertWaiting(UUID root, long userId, OutboxEventType stage, Instant failedAt, String source,
                                     Instant next, Instant now) {
                int n = super.insertWaiting(root, userId, stage, failedAt, source, next, now);
                if (poisoned.contains(userId)) {
                    throw new DataIntegrityViolationException("injected after insert");
                }
                return n;
            }
        };
    }

    /** okCalls번째 트랜잭션까지는 실제로 시작하고, 그 뒤는 연결 획득 실패(SQLSTATE 08001)로 거부한다 */
    private static final class FailingTransactions implements PlatformTransactionManager {
        final PlatformTransactionManager real;
        final int okCalls;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger refused = new AtomicInteger();

        FailingTransactions(PlatformTransactionManager real, int okCalls) {
            this.real = real;
            this.okCalls = okCalls;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            if (calls.incrementAndGet() > okCalls) {
                refused.incrementAndGet();
                throw new CannotCreateTransactionException("injected",
                        new SQLTransientConnectionException("injected", "08001"));
            }
            return real.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            real.commit(status);
        }

        @Override
        public void rollback(TransactionStatus status) {
            real.rollback(status);
        }
    }

    private DeadEventRecoverySweep sweep(RecoveryRepository repo, OutboxEventRecorder rec, PlatformTransactionManager tm) {
        return new DeadEventRecoverySweep(jdbcTemplate, repo, users, rec, props, integrity, pendingAnalysis, fallbackReader,
                ledgerQueries, jsonMapper, clock, tm, () -> ctx);
    }

    // ------------------------------------------------------------------ 데이터

    /** 자동 복구 대상 DEAD (연결 실패, 기록된 dead_at) */
    private long dead(long u, OutboxEventType type, Instant deadAt) {
        long id = record(u, type, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(1)));
        jdbcTemplate.update("UPDATE outbox_events SET status = 'DEAD', retry_count = 5, "
                + "last_error = 'CONNECTION_FAILURE:injected-test', dead_at = ? WHERE id = ?", Timestamp.from(deadAt), id);
        return id;
    }

    private int lineageEvents(UUID root) {
        return chain(root).size();
    }

    private int pid() {
        return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    private void awaitBlockedBy(int blocker) throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            if (!jdbcTemplate.queryForList("SELECT pid FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND ? = ANY(pg_blocking_pids(pid))", Integer.class, blocker).isEmpty()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no session blocked by pid " + blocker);
    }

    // ================================================================== 발견 순환

    @Test
    void repeatedlyFailingDeadEventsAtTheFrontDoNotStarveLaterOnesInDiscovery() {
        long p1 = user("p1@example.com");
        long p2 = user("p2@example.com");
        long p3 = user("p3@example.com");
        long n1 = user("n1@example.com");
        long n2 = user("n2@example.com");
        Instant at = clock.instant();
        long d1 = dead(p1, OutboxEventType.ClassificationRequested, at);
        dead(p2, OutboxEventType.ClassificationRequested, at);
        dead(p3, OutboxEventType.ClassificationRequested, at);
        long e1 = dead(n1, OutboxEventType.AnomalyCheckRequested, at);
        long e2 = dead(n2, OutboxEventType.ForecastRequested, at);
        poisoned.addAll(List.of(p1, p2, p3));
        // 순환 없는 동작(재시작 직후와 같다): 새 인스턴스는 맨 앞 3건만 보고 모두 실패한다
        DeadEventRecoverySweep.RunResult fresh = sweep(poisonRepository(), recorder, transactionManager).runOnce(3, 100, 500);
        assertThat(fresh.discovered()).isZero();
        assertThat(fresh.failed()).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).as("INSERT rolled back").isZero();

        DeadEventRecoverySweep s = sweep(poisonRepository(), recorder, transactionManager);
        DeadEventRecoverySweep.RunResult r1 = s.runOnce(3, 100, 500);
        assertThat(r1.discovered()).isZero();
        assertThat(r1.failed()).isEqualTo(3);
        DeadEventRecoverySweep.RunResult r2 = s.runOnce(3, 100, 500);                 // 그 뒤부터: n1, n2, 다시 앞의 p1
        assertThat(r2.discovered()).isEqualTo(2);
        assertThat(r2.failed()).isEqualTo(1);
        assertThat(row(eventId(e1)).status()).isEqualTo(RecoveryRepository.WAITING);
        assertThat(row(eventId(e2)).status()).isEqualTo(RecoveryRepository.WAITING);
        assertThat(recoveries.find(eventId(d1))).isEmpty();
        // 실패 원인이 사라지면 같은 순환에서 처리되고, 이미 연결된 DEAD는 다시 발견하지 않는다
        poisoned.clear();
        DeadEventRecoverySweep.RunResult r3 = s.runOnce(3, 100, 500);
        DeadEventRecoverySweep.RunResult r4 = s.runOnce(3, 100, 500);
        assertThat(r3.discovered() + r4.discovered()).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(5);
        assertThat(s.runOnce(3, 100, 500).discovered()).isZero();
        assertThat(r1.aborted() || r2.aborted() || r3.aborted() || r4.aborted()).isFalse();
    }

    // ================================================================== WAITING 연기

    @Test
    void failingWaitingRootsAreDeferredOnceSoLaterDueRootsStartAndTheAttemptIsNeverSpent() {
        Instant t0 = clock.instant();
        long[] ps = {user("wp1@example.com"), user("wp2@example.com"), user("wp3@example.com")};
        long[] ns = {user("wn1@example.com"), user("wn2@example.com")};
        UUID[] pr = new UUID[3];
        UUID[] nr = new UUID[2];
        for (int i = 0; i < 3; i++) {
            pr[i] = eventId(dead(ps[i], OutboxEventType.ClassificationRequested, t0.minus(Duration.ofMinutes(10))));
        }
        for (int i = 0; i < 2; i++) {
            nr[i] = eventId(dead(ns[i], OutboxEventType.ClassificationRequested, t0.minus(Duration.ofMinutes(5))));
        }
        assertThat(sweepOnce().discovered()).isEqualTo(5);                       // 앞의 3건이 예정 시각도 이르다
        clock.set(t0.plus(Duration.ofHours(1)).plusSeconds(60));
        for (long p : ps) {
            poisoned.add(p);
        }
        DeadEventRecoverySweep s = sweep(recoveries, poisonRecorder(), transactionManager);
        Instant now1 = clock.instant();
        DeadEventRecoverySweep.RunResult r1 = s.runOnce(0, 3, 500);
        assertThat(r1.started()).isZero();
        assertThat(r1.failed()).isEqualTo(3);
        assertThat(r1.deferred()).isEqualTo(3);
        for (UUID root : pr) {
            RecoveryRepository.Row r = row(root);
            assertThat(r.status()).isEqualTo(RecoveryRepository.WAITING);
            assertThat(r.attempt()).as("attempt not spent").isZero();
            assertThat(r.holdReason()).isNull();
            assertThat(r.activeEventId()).isNull();
            assertThat(r.nextAttemptAt()).isEqualTo(now1.plus(RecoveryPolicy.HOLD_DELAY));
            assertThat(lineageEvents(root)).as("recovery event INSERT rolled back").isZero();
        }
        // 같은 시각의 다음 실행: 미룬 행은 아직 예정이 아니고 뒤쪽 정상 후보가 시작된다 (같은 실패 후보가 곧바로 다시 앞을 차지하지 않는다)
        DeadEventRecoverySweep.RunResult r2 = s.runOnce(0, 3, 500);
        assertThat(r2.started()).isEqualTo(2);
        assertThat(r2.failed()).isZero();
        for (UUID root : nr) {
            assertThat(row(root).status()).isEqualTo(RecoveryRepository.IN_PROGRESS);
            assertThat(row(root).attempt()).isEqualTo(1);
        }
        // 10분 뒤 다시 실패해도 attempt는 그대로이고 다시 미뤄진다
        clock.advance(RecoveryPolicy.HOLD_DELAY);
        DeadEventRecoverySweep.RunResult r3 = s.runOnce(0, 3, 500);
        assertThat(r3.failed()).isEqualTo(3);
        assertThat(r3.deferred()).isEqualTo(3);
        for (UUID root : pr) {
            assertThat(row(root).attempt()).isZero();
            assertThat(row(root).nextAttemptAt()).isEqualTo(clock.instant().plus(RecoveryPolicy.HOLD_DELAY));
        }
    }

    @Test
    void theThreeAttemptCapIsUnchangedByDeferredFailures() {
        long u = user("cap@example.com");
        Instant t0 = clock.instant();
        UUID root = eventId(dead(u, OutboxEventType.ClassificationRequested, t0));
        tx.executeWithoutResult(s -> recoveries.insertWaiting(root, u, OutboxEventType.ClassificationRequested, t0,
                "RECORDED", t0, t0));
        for (int k = 0; k < 2; k++) {                                              // 실제 상태 전이로 attempt 2까지
            UUID active = eventId(dead(u, OutboxEventType.ClassificationRequested, t0));
            int done = k;
            tx.executeWithoutResult(s -> {
                assertThat(recoveries.start(root, done, active, OutboxEventType.ClassificationRequested, t0)).isOne();
                assertThat(recoveries.chainFailedWaiting(root, active, OutboxEventType.ClassificationRequested, t0, t0))
                        .isOne();
            });
        }
        assertThat(row(root).attempt()).isEqualTo(2);
        poisoned.add(u);
        DeadEventRecoverySweep s = sweep(recoveries, poisonRecorder(), transactionManager);
        for (int i = 0; i < 3; i++) {
            DeadEventRecoverySweep.RunResult r = s.runOnce(0, 100, 500);
            assertThat(r.failed()).isOne();
            assertThat(r.deferred()).isOne();
            assertThat(row(root).attempt()).isEqualTo(2);
            assertThat(row(root).status()).isEqualTo(RecoveryRepository.WAITING);
            clock.advance(RecoveryPolicy.HOLD_DELAY);
        }
        poisoned.clear();
        assertThat(s.runOnce(0, 100, 500).started()).isOne();                    // 원인이 사라지면 세 번째 시도 하나만
        assertThat(row(root).attempt()).isEqualTo(RecoveryPolicy.MAX_ATTEMPTS);
        assertThat(lineageEvents(root)).isOne();
        assertThat(s.runOnce(0, 100, 500).started()).isZero();                   // IN_PROGRESS: 더 만들지 않는다
    }

    // ================================================================== AWAITING 연기

    /** 실제 상태 전이로 AWAITING_FORECAST 행 (FORECAST 단계, 지금 버전 기록, 예정 시각 = 지금) */
    private UUID awaiting(long u) {
        Instant t0 = clock.instant();
        UUID root = eventId(dead(u, OutboxEventType.ForecastRequested, t0));
        long activeId = forecastEvent(u);
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = ? WHERE id = ?",
                Timestamp.from(t0), activeId);
        UUID active = eventId(activeId);
        tx.executeWithoutResult(s -> {
            recoveries.insertWaiting(root, u, OutboxEventType.ForecastRequested, t0, "RECORDED", t0, t0);
            assertThat(recoveries.start(root, 0, active, OutboxEventType.ForecastRequested, t0)).isOne();
            assertThat(recoveries.awaitFromActive(root, active, ledger(u), analysis(u), 0, t0, t0.minusSeconds(1)))
                    .isOne();
        });
        return root;
    }

    /** relay가 확인용 FORECAST를 처리했지만 근거(스냅샷)가 없는 경우와 같게 다시 AWAITING으로 */
    private void forecastFinishedWithoutEvidence(UUID root, long u) {
        RecoveryRepository.Row r = row(root);
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = ? WHERE event_id = ?",
                Timestamp.from(clock.instant()), r.activeEventId());
        tx.executeWithoutResult(s -> assertThat(recoveries.awaitFromActive(root, r.activeEventId(), ledger(u), analysis(u),
                0, clock.instant(), clock.instant())).isOne());
    }

    @Test
    void failingAwaitingConfirmationsAreDeferredWithoutSpendingTheTwoRequestCap() {
        long p = analysedUser("ap@example.com");
        long n = analysedUser("an@example.com");
        UUID pRoot = awaiting(p);
        clock.advance(Duration.ofSeconds(1));
        UUID nRoot = awaiting(n);
        poisoned.add(p);
        DeadEventRecoverySweep s = sweep(recoveries, poisonRecorder(), transactionManager);
        DeadEventRecoverySweep.RunResult r1 = s.runOnce(0, 100, 1);                 // 상한 1: 앞의 실패 후보만
        assertThat(r1.failed()).isOne();
        assertThat(r1.deferred()).isOne();
        assertThat(row(pRoot).status()).isEqualTo(RecoveryRepository.AWAITING);
        assertThat(row(pRoot).forecastRequests()).isZero();
        assertThat(lineageEvents(pRoot)).as("follow-up INSERT rolled back").isZero();
        DeadEventRecoverySweep.RunResult r2 = s.runOnce(0, 100, 1);                 // 뒤쪽 정상 후보
        assertThat(r2.followUps()).isOne();
        assertThat(row(nRoot).forecastRequests()).isOne();
        // 원인이 사라지면 확인 요청 2회까지만, 그 사이 실패는 횟수를 쓰지 않는다
        poisoned.clear();
        clock.advance(RecoveryPolicy.HOLD_DELAY);
        assertThat(s.runOnce(0, 100, 1).followUps()).isOne();
        assertThat(row(pRoot).forecastRequests()).isOne();
        forecastFinishedWithoutEvidence(pRoot, p);
        poisoned.add(p);
        assertThat(s.runOnce(0, 100, 1).deferred()).isOne();
        assertThat(row(pRoot).forecastRequests()).isOne();
        poisoned.clear();
        clock.advance(RecoveryPolicy.HOLD_DELAY);
        assertThat(s.runOnce(0, 100, 1).followUps()).isOne();
        assertThat(row(pRoot).forecastRequests()).isEqualTo(DeadEventRecoverySweep.MAX_FORECAST_REQUESTS);
        forecastFinishedWithoutEvidence(pRoot, p);
        Instant now = clock.instant();
        assertThat(s.runOnce(0, 100, 1).followUps()).isZero();                    // 소진: 24시간 뒤 근거 확인만
        assertThat(row(pRoot).forecastRequests()).isEqualTo(2);
        assertThat(row(pRoot).nextAttemptAt()).isEqualTo(now.plus(Duration.ofHours(24)));
        assertThat(lineageEvents(pRoot)).isEqualTo(2);
    }

    // ================================================================== 조건부 연기와 다른 작업자의 경쟁

    private interface Change {
        void apply(RecoveryRepository.Row seen, Instant now);
    }

    /**
     * 다른 작업자가 users를 쥔 채 상태를 바꾸는 동안 연기 트랜잭션(① users → ④ 조건부 UPDATE)이 그 잠금을 기다리게 하고,
     * 바뀐 상태가 커밋된 뒤 연기가 0건인지 본다 (실제 잠금 대기, 주입 없음).
     */
    private int deferRacing(long u, RecoveryRepository.Row seen, Change change) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger otherPid = new AtomicInteger();
        Future<?> other = pool.submit(() -> tx.executeWithoutResult(s -> {
            users.lockForLedgerUpdate(u).orElseThrow();
            otherPid.set(pid());
            held.countDown();
            try {
                assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            change.apply(seen, clock.instant());
        }));
        assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
        Instant now = clock.instant();
        Future<Integer> defer = pool.submit(() -> tx.execute(s -> {
            users.lockForLedgerUpdate(u).orElseThrow();
            return recoveries.deferAfterFailure(seen, now.plus(RecoveryPolicy.HOLD_DELAY), now);
        }));
        awaitBlockedBy(otherPid.get());
        go.countDown();
        other.get(30, TimeUnit.SECONDS);
        return defer.get(30, TimeUnit.SECONDS);
    }

    private RecoveryRepository.Row dueWaiting(long u) {
        Instant t0 = clock.instant();
        UUID root = eventId(dead(u, OutboxEventType.ClassificationRequested, t0));
        tx.executeWithoutResult(s -> recoveries.insertWaiting(root, u, OutboxEventType.ClassificationRequested, t0,
                "RECORDED", t0, t0));
        return recoveries.dueRows(RecoveryRepository.WAITING, clock.instant(), 100).stream()
                .filter(r -> r.rootEventId().equals(root)).findFirst().orElseThrow();
    }

    @Test
    void theConditionalDeferNeverOverwritesAConcurrentStartCompletionLaterScheduleOrManualDecision() throws Exception {
        // 다른 작업자가 복구를 시작했다
        long u1 = user("race-start@example.com");
        RecoveryRepository.Row s1 = dueWaiting(u1);
        UUID active = eventId(record(u1, OutboxEventType.ClassificationRequested, Map.of("trigger", "MANUAL_CREATED",
                "transaction_ids", List.of(1))));
        assertThat(deferRacing(u1, s1, (seen, now) -> assertThat(recoveries.start(seen.rootEventId(), 0, active,
                OutboxEventType.ClassificationRequested, now)).isOne())).isZero();
        assertThat(row(s1.rootEventId()).status()).isEqualTo(RecoveryRepository.IN_PROGRESS);
        assertThat(row(s1.rootEventId()).nextAttemptAt()).isNull();
        assertThat(row(s1.rootEventId()).attempt()).isOne();

        // 다른 작업자가 더 늦은 예정 시각으로 미뤘다 (예: HOLD) → 그 시각을 보존한다
        long u2 = user("race-later@example.com");
        RecoveryRepository.Row s2 = dueWaiting(u2);
        Instant later = clock.instant().plus(Duration.ofHours(6));
        assertThat(deferRacing(u2, s2, (seen, now) -> assertThat(recoveries.postpone(seen.rootEventId(),
                RecoveryRepository.WAITING, later, now)).isOne())).isZero();
        assertThat(row(s2.rootEventId()).nextAttemptAt()).isEqualTo(later);

        // 다른 작업자가 수동 확인 대상으로 바꿨다
        long u3 = user("race-manual@example.com");
        RecoveryRepository.Row s3 = dueWaiting(u3);
        assertThat(deferRacing(u3, s3, (seen, now) -> assertThat(recoveries.toManual(seen.rootEventId(),
                RecoveryRepository.WAITING, "ATTEMPTS_EXHAUSTED", now)).isOne())).isZero();
        assertThat(row(s3.rootEventId()).status()).isEqualTo(RecoveryRepository.MANUAL);
        assertThat(row(s3.rootEventId()).nextAttemptAt()).isNull();

        // AWAITING을 다른 작업자가 완료했다
        long u4 = analysedUser("race-complete@example.com");
        UUID root4 = awaiting(u4);
        RecoveryRepository.Row s4 = recoveries.dueRows(RecoveryRepository.AWAITING, clock.instant(), 100).stream()
                .filter(r -> r.rootEventId().equals(root4)).findFirst().orElseThrow();
        assertThat(deferRacing(u4, s4, (seen, now) -> assertThat(recoveries.completeFromAwaiting(seen.rootEventId(),
                "SUPERSEDED", now, now)).isOne())).isZero();
        assertThat(row(root4).status()).isEqualTo(RecoveryRepository.COMPLETED);
        assertThat(row(root4).nextAttemptAt()).isNull();

        // 대조: 아무도 바꾸지 않았으면 정확히 1건, 다시 해도 (예정 시각이 바뀌어) 0건
        long u5 = user("race-none@example.com");
        RecoveryRepository.Row s5 = dueWaiting(u5);
        Instant now = clock.instant();
        Integer first = tx.execute(s -> recoveries.deferAfterFailure(s5, now.plus(RecoveryPolicy.HOLD_DELAY), now));
        Integer again = tx.execute(s -> recoveries.deferAfterFailure(s5, now.plus(RecoveryPolicy.HOLD_DELAY), now));
        assertThat(first).isOne();
        assertThat(again).isZero();
        assertThat(row(s5.rootEventId()).attempt()).isZero();
        assertThat(row(s5.rootEventId()).status()).isEqualTo(RecoveryRepository.WAITING);
    }

    // ================================================================== 전체 장애·시간 예산

    @Test
    void aDatabaseOutageStopsTheRunWithoutDeferringOrTouchingFurtherCandidates() {
        Instant t0 = clock.instant();
        long[] us = {user("o1@example.com"), user("o2@example.com"), user("o3@example.com")};
        for (long u : us) {
            dead(u, OutboxEventType.ClassificationRequested, t0);
        }
        assertThat(sweepOnce().discovered()).isEqualTo(3);
        clock.advance(Duration.ofHours(1));
        List<RecoveryRepository.Row> before = recoveries.dueRows(RecoveryRepository.WAITING, clock.instant(), 10);
        assertThat(before).hasSize(3);

        // 항목 트랜잭션 시작에서 장애: 첫 항목만 처리하고 멈춘다(연기 UPDATE·다음 항목·AWAITING 단계 없음)
        FailingTransactions tm = new FailingTransactions(transactionManager, 1);
        DeadEventRecoverySweep.RunResult r = sweep(recoveries, recorder, tm).runOnce(500, 100, 500);
        assertThat(r.aborted()).isTrue();
        assertThat(r.started()).isOne();
        assertThat(r.failed()).isZero();
        assertThat(r.deferred()).isZero();
        assertThat(tm.refused.get()).as("no further transaction after the outage").isOne();
        assertThat(recoveries.dueRows(RecoveryRepository.WAITING, clock.instant(), 10)).containsExactlyElementsOf(
                before.subList(1, 3));                                             // 남은 두 행은 그대로

        // 국소 오류 뒤 연기 트랜잭션에서 장애: 연기하지 않고 멈춘다
        long poison = before.get(1).userId();
        poisoned.add(poison);
        FailingTransactions tm2 = new FailingTransactions(transactionManager, 1);
        DeadEventRecoverySweep.RunResult r2 = sweep(recoveries, poisonRecorder(), tm2).runOnce(500, 100, 500);
        assertThat(r2.aborted()).isTrue();
        assertThat(r2.failed()).isOne();
        assertThat(r2.deferred()).isZero();
        assertThat(tm2.refused.get()).isOne();
        assertThat(row(before.get(1).rootEventId())).isEqualTo(before.get(1));
        assertThat(row(before.get(2).rootEventId())).isEqualTo(before.get(2));
    }

    @Test
    void theTimeBudgetStillLimitsARunWithFailures() {
        Instant t0 = clock.instant();
        long[] us = {user("b1@example.com"), user("b2@example.com"), user("b3@example.com")};
        for (long u : us) {
            dead(u, OutboxEventType.ClassificationRequested, t0);
            poisoned.add(u);
        }
        assertThat(sweepOnce().discovered()).isEqualTo(3);
        clock.advance(Duration.ofHours(1));
        AtomicInteger checks = new AtomicInteger();
        DeadEventRecoverySweep.RunResult r = sweep(recoveries, poisonRecorder(), transactionManager)
                .runOnce(500, 100, 500, () -> checks.incrementAndGet() <= 1);   // 발견 후보 없음 → 첫 WAITING 항목까지만
        assertThat(r.failed()).isOne();
        assertThat(r.deferred()).isOne();
        assertThat(r.aborted()).isFalse();
    }
}
