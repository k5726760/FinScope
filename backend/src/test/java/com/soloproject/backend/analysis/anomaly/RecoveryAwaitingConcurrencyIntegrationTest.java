package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.maintenance.OutboxRetentionJob;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;
import com.soloproject.backend.recovery.RecoveryRepository;

/**
 * AWAITING_FORECAST 종료·리스 손실 롤백·동시 스윕·relay와 스윕의 잠금 순서·실제 복구 뒤 PUBLISHED 정리 (P5 5-8).
 * 경쟁은 latch와 pg_stat_activity의 잠금 대기로 만든다(우연한 타이밍에 기대지 않는다).
 */
class RecoveryAwaitingConcurrencyIntegrationTest extends RecoveryTestSupport {

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    private long firstFood(long u) {
        return jdbcTemplate.queryForObject("SELECT min(id) FROM transactions WHERE user_id = ?", Long.class, u);
    }

    /** CLASSIFY DEAD → 발견 → 복구 이벤트 생성까지 (IN_PROGRESS), root 반환 */
    private UUID inProgress(OutboxRelay relay, long u) {
        long e0 = classifyEvent(u, firstFood(u));
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        sw.failClassify = false;
        return root;
    }

    /** 이 사용자 FORECAST 호출 때마다 analysis_version을 올려 결과를 버리게 한다 (Discarded VERSION_CHANGED) */
    private void discardForecasts(long u, AtomicInteger times) {
        sw.beforeCall = stage -> {
            if ("forecast".equals(stage) && times.getAndDecrement() > 0) {
                jdbcTemplate.update("UPDATE users SET analysis_version = analysis_version + 1 WHERE id = ?", u);
            }
        };
    }

    // ================================================================== AWAITING_FORECAST

    @Test
    void aDiscardedForecastAwaitsThenAConfirmationForecastCompletesTheRootWithoutForcingCompletion() {
        long u = analysedUser("a1@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        RecoveryRepository.Row a = row(root);
        assertThat(a.status()).isEqualTo("AWAITING_FORECAST");
        assertThat(a.rootRecoveredAt()).isNotNull();                              // 분석 단계는 복구됨
        assertThat(a.awaitAnalysis()).isEqualTo(analysis(u));
        assertThat(integrity.state(u).analysisUnresolved()).isFalse();
        assertThat(integrity.state(u).forecastRefreshFailed()).isFalse();         // 확인 대기는 실패가 아니다

        clock.set(a.nextAttemptAt().minusNanos(1000));
        assertThat(sweepOnce().followUps()).isZero();
        clock.set(a.nextAttemptAt());
        DeadEventRecoverySweep.RunResult r = sweepOnce();
        assertThat(r.followUps()).isEqualTo(1);                                   // 근거 없음 → 확인용 후속 FORECAST
        long follow = chain(root).getLast();
        assertThat(payload(follow).get("trigger").asString()).isEqualTo("SAFETY_BATCH");
        assertThat(payload(follow).get("reason").asString()).isEqualTo("RECOVERY_CONFIRMATION");
        assertThat(row(root).attempt()).isEqualTo(1);                             // 복구 시도를 새로 쓰지 않는다
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("COMPLETED");
        assertThat(row(root).forecastResult()).isEqualTo("SAVED");
        assertThat(row(root).forecastRequests()).isEqualTo(1);
    }

    @Test
    void aSnapshotMadeAfterAwaitingForTheCurrentAsOfIsEvidenceButOlderOrOtherAsOfSnapshotsAreNot() {
        long u = analysedUser("a2@example.com");
        OutboxRelay relay = fullRelay();
        forecastEvent(u);
        drainAll(relay);                                                          // 실패 전 스냅샷 (오래된 근거)
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
        clock.set(row(root).nextAttemptAt());
        assertThat(sweepOnce().followUps()).isEqualTo(1);                         // 이전 스냅샷은 근거가 아니다
        jdbcTemplate.update("""
                UPDATE outbox_recoveries SET status = 'AWAITING_FORECAST', active_event_id = NULL, awaiting_since = ?,
                       await_ledger_version = 0, await_analysis_version = 0, await_profile_version = 0, next_attempt_at = ?,
                       forecast_requests = 0 WHERE root_event_id = ?""", Timestamp.from(clock.instant()),
                Timestamp.from(clock.instant()), root);   // 같은 AWAITING을 다시 만든다 (fixture)
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", chain(root).getLast());   // 후속 요청 제거 fixture

        clock.advance(Duration.ofMinutes(1));
        forecastEvent(u);
        sw.beforeCall = s -> { };
        drainAll(relay);                                                          // 일반 파이프라인이 새 스냅샷 저장
        jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2019-10-20', version = version + 1 "
                + "WHERE user_id = ?", u);                                         // 기준일이 바뀜 (이벤트 없는 fixture)
        clock.set(row(root).nextAttemptAt().plus(Duration.ofHours(1)));
        assertThat(sweepOnce().followUps()).isEqualTo(1);                         // 다른 기준일 스냅샷은 근거가 아니다
        jdbcTemplate.update("""
                UPDATE outbox_recoveries SET status = 'AWAITING_FORECAST', active_event_id = NULL, awaiting_since = ?,
                       await_ledger_version = 0, await_analysis_version = 0, await_profile_version = 0, next_attempt_at = ?,
                       forecast_requests = 0 WHERE root_event_id = ?""", Timestamp.from(clock.instant()),
                Timestamp.from(clock.instant()), root);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", chain(root).getLast());
        clock.advance(Duration.ofMinutes(1));
        forecastEvent(u);
        drainAll(relay);                                                          // 지금 기준일로 새 스냅샷
        clock.set(row(root).nextAttemptAt().plus(Duration.ofMinutes(5)));
        int events = count("SELECT count(*) FROM outbox_events");
        DeadEventRecoverySweep.RunResult r = sweepOnce();
        assertThat(r.completed()).isEqualTo(1);
        assertThat(row(root).forecastResult()).isEqualTo("SUPERSEDED");
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);   // 후속 요청 없이 근거로 완료
    }

    @Test
    void aSnapshotWithEnoughVersionsButCreatedBeforeAwaitingIsNotEvidenceWhileOneCreatedAfterIs() {
        long u = analysedUser("a4@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        RecoveryRepository.Row a = row(root);
        assertThat(a.status()).isEqualTo("AWAITING_FORECAST");
        forecastEvent(u);
        sw.beforeCall = s -> { };
        drainAll(relay);                                                          // 지금 버전의 정상 스냅샷
        clock.set(row(root).nextAttemptAt());
        // 같은 스냅샷의 생성 시각만 AWAITING 시작 직전으로 (버전·기준일은 근거 조건을 만족) fixture
        jdbcTemplate.update("UPDATE monthly_pattern_snapshots SET generated_at = ? WHERE user_id = ?",
                Timestamp.from(a.awaitingSince().minusSeconds(1)), u);
        assertThat(sweepOnce().followUps()).isEqualTo(1);                         // AWAITING 전 결과는 근거가 아니다
        jdbcTemplate.update("UPDATE outbox_recoveries SET status = 'AWAITING_FORECAST', active_event_id = NULL, "
                + "awaiting_since = ?, await_ledger_version = 0, await_analysis_version = 0, await_profile_version = 0, "
                + "next_attempt_at = ?, forecast_requests = 0 WHERE root_event_id = ?", Timestamp.from(a.awaitingSince()),
                Timestamp.from(clock.instant()), root);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", chain(root).getLast());
        jdbcTemplate.update("UPDATE monthly_pattern_snapshots SET generated_at = ? WHERE user_id = ?",
                Timestamp.from(a.awaitingSince().plusNanos(1000)), u);             // AWAITING 직후 생성
        assertThat(sweepOnce().completed()).isEqualTo(1);
        assertThat(row(root).forecastResult()).isEqualTo("SUPERSEDED");
    }

    @Test
    void whenBothConfirmationForecastsAreDiscardedTheRootStaysAwaitingAndIsFlaggedNotCompleted() {
        long u = analysedUser("a3@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(100));
        drainAll(relay);
        for (int i = 1; i <= 2; i++) {
            clock.set(row(root).nextAttemptAt());
            assertThat(sweepOnce().followUps()).isEqualTo(1);
            drainAll(relay);
            assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
            assertThat(row(root).forecastRequests()).isEqualTo(i);
        }
        clock.set(row(root).nextAttemptAt());
        int events = count("SELECT count(*) FROM outbox_events");
        assertThat(sweepOnce().followUps()).isZero();
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");           // 근거 없이 COMPLETED로 바꾸지 않는다
        assertThat(row(root).nextAttemptAt()).isEqualTo(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                .plus(Duration.ofHours(24)));
        assertThat(integrity.state(u).forecastRefreshFailed()).isTrue();
        assertThat(integrity.state(u).analysisUnresolved()).isFalse();
    }

    // ================================================================== 원자성·동시성

    private void waitForLockWait() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Integer n = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND wait_event_type = 'Lock'", Integer.class);
            if (n != null && n > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no lock wait observed");
    }

    @Test
    void losingTheLeaseWhileWaitingForTheUserLockRollsBackTheRecoveryStateWithTheBusinessChange() throws Exception {
        long u = analysedUser("c1@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        long rec = chain(root).getFirst();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TransactionTemplate t = new TransactionTemplate(transactionManager);
        Future<?> blocker = pool.submit(() -> t.executeWithoutResult(s -> {
            users.lockForLedgerUpdate(u);
            locked.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        locked.await(10, TimeUnit.SECONDS);
        Future<OutboxRelay.TickResult> run = pool.submit(relay::runOnce);
        waitForLockWait();                                                        // 저장 트랜잭션이 users를 기다린다
        clock.advance(Duration.ofMinutes(3));                                     // 선점 120초 만료
        release.countDown();
        blocker.get(10, TimeUnit.SECONDS);
        run.get(30, TimeUnit.SECONDS);
        assertThat(lastError(rec)).startsWith("LEASE_EXPIRED");
        RecoveryRepository.Row r = row(root);
        assertThat(r.status()).isEqualTo("IN_PROGRESS");
        assertThat(r.activeEventId()).isEqualTo(eventId(rec));                    // 복구 기록도 롤백
        assertThat(r.rootRecoveredAt()).isNull();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'")).isZero();
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("COMPLETED");
    }

    @Test
    void concurrentSweepsRegisterAndStartEachRootExactlyOnce() throws Exception {
        OutboxRelay relay = fullRelay();
        List<UUID> roots = new ArrayList<>();
        sw.failClassify = true;
        for (int i = 0; i < 6; i++) {
            long u = analysedUser("s" + i + "@example.com");
            long e = classifyEvent(u, firstFood(u));
            runUntilDead(relay, e);
            roots.add(eventId(e));
        }
        for (int round = 0; round < 2; round++) {                                 // 0: 발견 경쟁, 1: 생성 경쟁
            if (round == 1) {
                clock.advance(Duration.ofHours(2));
            }
            CountDownLatch go = new CountDownLatch(1);
            List<Future<DeadEventRecoverySweep.RunResult>> f = new ArrayList<>();
            for (int k = 0; k < 3; k++) {
                DeadEventRecoverySweep s = sweep();
                f.add(pool.submit(() -> {
                    go.await();
                    return s.runOnce(500, 100, 500);
                }));
            }
            go.countDown();
            for (Future<DeadEventRecoverySweep.RunResult> x : f) {
                x.get(60, TimeUnit.SECONDS);
            }
        }
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(6);
        for (UUID root : roots) {
            assertThat(chain(root)).hasSize(1);                                   // 복구 이벤트 정확히 1개
            assertThat(row(root).attempt()).isEqualTo(1);
            assertThat(row(root).status()).isEqualTo("IN_PROGRESS");
        }
    }

    @Test
    void theSweepWaitsForTheUserLockBeforeTheRecoveryRowSoARelayStyleSaveNeverDeadlocksWithIt() throws Exception {
        long u = analysedUser("c3@example.com");
        OutboxRelay relay = fullRelay();
        long e0 = classifyEvent(u, firstFood(u));
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        long other = forecastEvent(u);                                            // relay가 처리 중인 다른 이벤트 역할
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch sweepWaiting = new CountDownLatch(1);
        TransactionTemplate t = new TransactionTemplate(transactionManager);
        // relay 저장과 같은 순서: ⓪ 처리 중 이벤트 행 → ① users → (스윕이 users를 기다리는 동안) ④ 복구 행
        Future<?> relayLike = pool.submit(() -> t.executeWithoutResult(s -> {
            jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE id = ? FOR UPDATE", Long.class, other);
            users.lockForLedgerUpdate(u);
            holding.countDown();
            try {
                sweepWaiting.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            recoveries.lock(root);
        }));
        holding.await(10, TimeUnit.SECONDS);
        Future<DeadEventRecoverySweep.RunResult> s = pool.submit(this::sweepOnce);
        waitForLockWait();
        sweepWaiting.countDown();
        relayLike.get(30, TimeUnit.SECONDS);                                      // 교착 상태 없이 끝난다
        assertThat(s.get(30, TimeUnit.SECONDS).started()).isEqualTo(1);
        assertThat(row(root).status()).isEqualTo("IN_PROGRESS");
    }

    // ================================================================== 실제 복구 뒤 PUBLISHED 정리

    @Test
    void afterARealRecoveryCompletesItsChainCanBeDeletedButTheRecordStaysAndNothingIsRecoveredAgain() {
        long u = analysedUser("p1@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("COMPLETED");
        long u2 = analysedUser("p2@example.com");
        UUID open = inProgress(relay, u2);
        sw.failAnomaly = true;
        relay.runOnce();
        runUntilDead(relay, chain(open).get(1));
        sweepOnce();                                                              // open root: WAITING (미완료)
        assertThat(row(open).status()).isEqualTo("WAITING");

        jdbcTemplate.update("UPDATE outbox_events SET published_at = ? WHERE status = 'PUBLISHED'",
                Timestamp.from(clock.instant().minus(Duration.ofDays(31))));
        OutboxRetentionJob job = new OutboxRetentionJob(jdbcTemplate, clock);
        OutboxRetentionJob.RunResult res = job.runOnce(Duration.ofDays(30), 1000, 50, () -> true);
        assertThat(res.failed()).isFalse();
        assertThat(chain(root)).isEmpty();                                        // 완료된 계보는 지운다
        assertThat(chain(open)).isNotEmpty();                                     // 미완료 계보는 남긴다
        assertThat(count("SELECT count(*) FROM outbox_events WHERE status = 'DEAD'")).isEqualTo(3);   // DEAD는 남긴다 (u1 원래 DEAD, u2 원래·후속 DEAD)
        assertThat(row(root).status()).isEqualTo("COMPLETED");                    // 완료 기록 보존
        int events = count("SELECT count(*) FROM outbox_events");
        clock.advance(Duration.ofDays(1));
        sw.failAnomaly = false;
        sweep().runOnce(500, 0, 0);                                               // 발견만: 이미 연결된 DEAD를 다시 잡지 않는다
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(2);
    }
}
