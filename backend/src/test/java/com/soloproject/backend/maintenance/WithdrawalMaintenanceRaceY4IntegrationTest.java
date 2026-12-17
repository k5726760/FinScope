package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.account.withdrawal.WithdrawalTestHooks;
import com.soloproject.backend.account.withdrawal.WithdrawalWriter;

/**
 * 통합 테스트 (PY Y4-A, 설계 §7.2 #21): 유지보수 작업을 <b>켠 상태</b>에서 회원 탈퇴와의 실제 PostgreSQL 경쟁. Y3에서는 유지보수 기본
 * OFF라 직접 경쟁 검증이 없었다. 이 테스트 전용 컨텍스트에서만 {@code app.maintenance.enabled=true}(운영·local·test 기본값 false 그대로,
 * 사진 고아 정리 스위치는 끈 채 둔다). cron 시각을 기다리지 않고 {@code @Scheduled} 진입 메서드를 직접 불러 전용 실행기에서 돌린다.
 * 탈퇴는 HTTP·BCrypt 없이 {@link WithdrawalWriter}를 직접 부른다. 잠금 대기는 {@code pg_blocking_pids}로 확인한다.
 * <ul>
 *   <li>21a 탈퇴가 users를 쥔 동안 안전 배치 → 배치가 그 사용자에서 기다린 뒤 사용자 없음으로 국소 실패, 이벤트를 다시 만들지 않고 다른
 *       사용자는 정상 처리, 재실행에도 반복 대상 아님</li>
 *   <li>21b 안전 배치가 users를 쥔 동안 탈퇴 → 탈퇴가 배치에서 기다린 뒤 진행하고, 배치가 만든 이벤트까지 함께 삭제</li>
 *   <li>21c 탈퇴가 DEAD 이벤트 행을 쥔 동안 복구 스윕 → {@code SKIP LOCKED}로 그 사용자를 건너뛰고(대기 없음) 다른 사용자의 DEAD만
 *       발견, 탈퇴 뒤 재실행에도 복구 행 재생성 없음</li>
 * </ul>
 */
@TestPropertySource(properties = {"app.maintenance.enabled=true", "app.maintenance.recovery.interval=1h"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WithdrawalMaintenanceRaceY4IntegrationTest extends MaintenanceTestSupport {

    @Autowired private MaintenanceScheduler scheduler;
    @Autowired private WithdrawalWriter withdrawalWriter;

    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void idleFirst() throws InterruptedException {
        awaitIdle("recovery");                                                          // 기동 직후 fixedDelay 첫 실행
        awaitIdle("safety");
    }

    @AfterEach
    void resetHooks() {
        release.countDown();
        WithdrawalTestHooks.clear(withdrawalWriter);
    }

    private void awaitIdle(String job) throws InterruptedException {
        for (int i = 0; i < 800 && scheduler.isRunning(job); i++) {
            Thread.sleep(25);
        }
        assertThat(scheduler.isRunning(job)).as("%s still running", job).isFalse();
    }

    private long pid() {
        return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Long.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** holderPid가 직접 막고 있고 SQL이 pattern과 맞는 Lock 대기 세션의 pid (전역 대기 수를 보지 않는다) */
    private long awaitWaiterBlockedBy(long holderPid, String pattern, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (true) {
            for (Map<String, Object> r : jdbcTemplate.queryForList("""
                    SELECT pid, query FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
                       AND ?::int = ANY (pg_blocking_pids(pid))""", holderPid)) {
                String q = (String) r.get("query");
                if (q != null && q.matches(pattern)) {
                    System.out.println("[y4-c21] holder pid=" + holderPid + " waiter pid=" + r.get("pid") + " query=" + q);
                    return ((Number) r.get("pid")).longValue();
                }
            }
            assertThat(System.nanoTime()).as("a session matching %s should wait on pid %s", pattern, holderPid)
                    .isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    /** 안전 배치 후보: 프로필 + 관측 충분 + 스냅샷 없음 */
    private long candidate(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u);
        return u;
    }

    private int events(long userId) {
        return count("SELECT count(*)::int FROM outbox_events WHERE user_id = ?", userId);
    }

    private void assertNothingLeftFor(long u) {
        assertThat(count("SELECT count(*)::int FROM users WHERE id = ?", u)).isZero();
        for (String t : List.of("financial_profiles", "import_batches", "transactions", "monthly_pattern_snapshots",
                "outbox_events", "outbox_recoveries", "alerts", "idempotency_keys", "account_tokens")) {
            assertThat(count("SELECT count(*)::int FROM " + t + " WHERE user_id = ?", u)).as(t).isZero();
        }
        assertThat(count("SELECT count(*)::int FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL' AND target_id = ?", u))
                .isOne();
    }

    private List<Map<String, Object>> eventsOf(long userId) {
        return jdbcTemplate.queryForList(
                "SELECT event_id, event_type, status FROM outbox_events WHERE user_id = ? ORDER BY id", userId);
    }

    @Test
    void scenario21aSafetyBatchWaitingOnAnInFlightWithdrawalSkipsTheGoneUserWithoutRecreatingAnything() throws Exception {
        long u = candidate("y4-m21a@example.com");
        long v = candidate("y4-m21a-other@example.com");
        CountDownLatch beforeDelete = new CountDownLatch(1);
        AtomicLong withdrawalPid = new AtomicLong();
        WithdrawalTestHooks.install(withdrawalWriter, null, id -> {
            withdrawalPid.set(pid());
            beforeDelete.countDown();
            await(release);
        }, null);
        CompletableFuture<WithdrawalWriter.Result> w = CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
        await(beforeDelete);                                                            // 탈퇴가 users(u) FOR NO KEY UPDATE 보유

        scheduler.safetyBatch();
        awaitWaiterBlockedBy(withdrawalPid.get(), "(?is).*\\bfrom\\s+users\\b.*\\bfor\\s+no\\s+key\\s+update\\b.*", 20_000);
        assertThat(scheduler.isRunning("safety")).isTrue();
        release.countDown();

        w.get(30, TimeUnit.SECONDS);
        awaitIdle("safety");
        assertNothingLeftFor(u);                                                        // 배치가 이벤트를 다시 만들지 않음
        assertThat(eventsOf(v)).singleElement().satisfies(e -> {                       // 다른 사용자는 정상 처리
            assertThat(e.get("event_type")).isEqualTo("ForecastRequested");
            assertThat(e.get("status")).isEqualTo("PENDING");
        });
        List<Map<String, Object>> vBefore = eventsOf(v);

        scheduler.safetyBatch();                                                        // 재실행: 반복 대상 아님, 중복 없음
        awaitIdle("safety");
        assertNothingLeftFor(u);
        assertThat(eventsOf(v)).isEqualTo(vBefore);
    }

    @Test
    void scenario21bWithdrawalWaitingOnAnInFlightSafetyBatchAlsoDeletesTheEventTheBatchCreated() throws Exception {
        long u = candidate("y4-m21b@example.com");
        long v = candidate("y4-m21b-other@example.com");
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            long blockerPid;
            try (PreparedStatement ps = blocker.prepareStatement("SELECT pg_backend_pid()"); ResultSet rs = ps.executeQuery()) {
                rs.next();
                blockerPid = rs.getLong(1);
            }
            try (PreparedStatement ps = blocker.prepareStatement(
                    "SELECT user_id FROM financial_profiles WHERE user_id = ? FOR UPDATE")) {
                ps.setLong(1, u);
                ps.executeQuery().close();                                              // 배치가 users(u)를 쥔 채 ②에서 멈추게 한다
            }
            scheduler.safetyBatch();
            long batchPid = awaitWaiterBlockedBy(blockerPid, "(?is).*\\bfinancial_profiles\\b.*\\bfor\\s+share\\b.*", 20_000);

            CompletableFuture<WithdrawalWriter.Result> w =
                    CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
            awaitWaiterBlockedBy(batchPid, "(?is).*\\bfrom\\s+users\\b.*\\bfor\\s+no\\s+key\\s+update\\b.*", 4_000);
            blocker.rollback();                                                         // lock_timeout 5초 안에 놓는다

            awaitIdle("safety");
            w.get(30, TimeUnit.SECONDS);
        }
        assertNothingLeftFor(u);                                                        // 배치가 만든 이벤트도 CASCADE로 삭제
        assertThat(eventsOf(v)).singleElement().satisfies(e -> assertThat(e.get("event_type")).isEqualTo("ForecastRequested"));
        List<Map<String, Object>> vBefore = eventsOf(v);
        scheduler.safetyBatch();
        awaitIdle("safety");
        assertNothingLeftFor(u);
        assertThat(eventsOf(v)).isEqualTo(vBefore);
    }

    @Test
    void scenario21cRecoverySweepSkipsTheDeadEventHeldByAnInFlightWithdrawalAndNeverRecreatesRecoveryRows() throws Exception {
        long u = user("y4-m21c@example.com");
        long v = user("y4-m21c-other@example.com");
        event(u, "ClassificationRequested", "DEAD", "{}");
        event(v, "ClassificationRequested", "DEAD", "{}");
        CountDownLatch beforeDelete = new CountDownLatch(1);
        WithdrawalTestHooks.install(withdrawalWriter, null, id -> {
            beforeDelete.countDown();
            await(release);
        }, null);
        CompletableFuture<WithdrawalWriter.Result> w = CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
        await(beforeDelete);                                                            // 탈퇴가 u의 DEAD 행 FOR UPDATE 보유

        scheduler.recovery();
        awaitIdle("recovery");                                                          // 탈퇴를 놓기 전에 끝난다: 대기 없음
        assertThat(w).isNotDone();
        assertThat(count("SELECT count(*)::int FROM outbox_recoveries WHERE user_id = ?", u)).isZero();
        int vRecoveries = count("SELECT count(*)::int FROM outbox_recoveries WHERE user_id = ?", v);
        assertThat(vRecoveries).isOne();                                                // 다른 사용자의 DEAD는 발견
        release.countDown();

        w.get(30, TimeUnit.SECONDS);
        assertNothingLeftFor(u);
        List<Map<String, Object>> vBefore = jdbcTemplate.queryForList(
                "SELECT root_event_id, status FROM outbox_recoveries WHERE user_id = ? ORDER BY root_event_id", v);
        scheduler.recovery();                                                           // 재실행: u 재생성 없음, v 중복 없음
        awaitIdle("recovery");
        assertNothingLeftFor(u);
        assertThat(count("SELECT count(*)::int FROM outbox_recoveries WHERE user_id = ?", v)).isEqualTo(vRecoveries);
        assertThat(jdbcTemplate.queryForList(
                "SELECT root_event_id, status FROM outbox_recoveries WHERE user_id = ? ORDER BY root_event_id", v))
                .hasSameSizeAs(vBefore);
    }
}
