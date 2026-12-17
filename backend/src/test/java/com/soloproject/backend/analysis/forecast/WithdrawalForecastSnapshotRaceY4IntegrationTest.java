package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.account.withdrawal.WithdrawalTestHooks;
import com.soloproject.backend.account.withdrawal.WithdrawalWriter;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

/**
 * 통합 테스트 (PY Y4-A, 설계 §7.2 #20): 실제 FORECAST 단계(WireMock Analytics, 실제 {@link ForecastWriter} 스냅샷 저장)와 회원 탈퇴
 * 쓰기 트랜잭션의 실제 PostgreSQL 경쟁. Y3에서는 Relay 구조(#18·#19)에 근거한 간접 검증이었다. 탈퇴는 HTTP·BCrypt 없이
 * {@link WithdrawalWriter}를 직접 부른다(#18·#19와 같음). 잠금 대기는 시간 지연이 아니라 {@code pg_blocking_pids}로 확인한다.
 * <ul>
 *   <li>20a Analytics 호출 중 탈퇴 커밋 → 저장 ⓪ 선점 확인 LOST, 스냅샷·알림·이벤트 0, 다시 처리할 것 없음</li>
 *   <li>20b 스냅샷 저장 트랜잭션 진행 중 탈퇴 → 탈퇴가 그 저장에서 기다린 뒤 진행하고, 저장된 스냅샷까지 함께 삭제</li>
 *   <li>20c 탈퇴 트랜잭션 진행 중(삭제 직전) 스냅샷 저장 → 저장이 탈퇴에서 기다린 뒤 LOST, 스냅샷 0</li>
 * </ul>
 * 모든 경우 다른 사용자의 스냅샷·이벤트는 그대로다.
 */
class WithdrawalForecastSnapshotRaceY4IntegrationTest extends ForecastTestSupport {

    @Autowired private WithdrawalWriter withdrawalWriter;

    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void resetHooks() {
        release.countDown();
        WithdrawalTestHooks.clear(withdrawalWriter);
    }

    /** 관측 92일·스냅샷 대상 사용자 (2019-10 예측) */
    private long forecastUser(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        return u;
    }

    /** 다른 사용자 b: 먼저 예측을 끝내 스냅샷을 만든다 */
    private long otherUserWithSnapshot() {
        long b = forecastUser("y4-f20-other@example.com");
        profileEvent(b);
        assertThat(relay().runOnce().results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertThat(snapshot(b, "2019-10-01")).isNotNull();
        return b;
    }

    private List<Map<String, Object>> rowsOf(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT 'snapshot' AS t, target_month::text AS k, ledger_version::text AS v FROM monthly_pattern_snapshots WHERE user_id = ?
                UNION ALL SELECT 'event', event_id::text, status FROM outbox_events WHERE user_id = ?
                UNION ALL SELECT 'alert', id::text, alert_type FROM alerts WHERE user_id = ?
                ORDER BY 1, 2""", userId, userId, userId);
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

    private long pid() {
        return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Long.class);
    }

    /** holderPid가 직접 막고 있는 Lock 대기 세션의 SQL (전역 대기 수가 아니라 그 세션에 막힌 것만) */
    private List<String> waitersBlockedBy(long holderPid) {
        return jdbcTemplate.queryForList("""
                SELECT query FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
                   AND ?::int = ANY (pg_blocking_pids(pid))""", String.class, holderPid);
    }

    private String awaitWaiterBlockedBy(long holderPid, String sqlPattern, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (true) {
            for (String q : waitersBlockedBy(holderPid)) {
                if (q != null && q.matches(sqlPattern)) {
                    return q;
                }
            }
            assertThat(System.nanoTime()).as("a session matching %s should wait on pid %s", sqlPattern, holderPid)
                    .isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** 실제 HTTP 클라이언트를 감싸 FORECAST 호출 직전에 끼어든다 */
    private static AnalyticsClient around(AnalyticsClient real, Runnable beforeForecast) {
        return new AnalyticsClient() {
            @Override
            public ClassificationResponse classify(ClassificationRequest request) {
                return real.classify(request);
            }

            @Override
            public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest request) {
                return real.detectAnomalies(request);
            }

            @Override
            public ForecastResponse forecast(ForecastRequest request) {
                beforeForecast.run();
                return real.forecast(request);
            }
        };
    }

    @Test
    void scenario20aWithdrawalDuringTheForecastCallMakesTheSnapshotSaveLost() {
        long b = otherUserWithSnapshot();
        List<Map<String, Object>> bBefore = rowsOf(b);
        long u = forecastUser("y4-f20a@example.com");
        profileEvent(u);
        int requestsBefore = FORECASTER.requests.size();
        ForecastStageHandler h = handler(around(client, () -> withdrawalWriter.withdraw(u, 0, "x", null)),
                new ForecastConfig.Limits(20000, 8_000_000));

        OutboxRelay.TickResult r = relay(h).runOnce();

        assertThat(r.results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(FORECASTER.requests.size()).isEqualTo(requestsBefore + 1);          // 실제 HTTP 호출은 있었다
        assertNothingLeftFor(u);                                                       // 스냅샷·알림·다음 이벤트 재생성 없음
        assertThat(relay().runOnce().processed()).isZero();                            // 다시 처리할 것 없음(무한 재시도 없음)
        assertThat(rowsOf(b)).isEqualTo(bBefore);
    }

    @Test
    void scenario20bWithdrawalWaitsForAnInFlightSnapshotSaveAndThenDeletesTheSnapshotToo() throws Exception {
        long b = otherUserWithSnapshot();
        List<Map<String, Object>> bBefore = rowsOf(b);
        long u = forecastUser("y4-f20b@example.com");
        profileEvent(u);
        ForecastStageHandler real = handler();
        CountDownLatch saved = new CountDownLatch(1);
        AtomicLong relayPid = new AtomicLong();
        StageHandler<ForecastInput, ForecastResults> h = new StageHandler<>() {
            @Override
            public OutboxEventType type() {
                return real.type();
            }

            @Override
            public ForecastInput prepare(ClaimedEvent event) {
                return real.prepare(event);
            }

            @Override
            public ForecastResults call(ClaimedEvent event, ForecastInput input, Lease lease) {
                return real.call(event, input, lease);
            }

            @Override
            public StageOutcome apply(ClaimedEvent event, ForecastInput input, ForecastResults result) {
                StageOutcome o = real.apply(event, input, result);                     // 실제 스냅샷 UPSERT (커밋 전)
                relayPid.set(pid());
                saved.countDown();
                await(release);
                return o;
            }
        };
        CompletableFuture<OutboxRelay.TickResult> relayRun = CompletableFuture.supplyAsync(() -> relay(h).runOnce());
        await(saved);
        assertThat(count("SELECT count(*)::int FROM monthly_pattern_snapshots WHERE user_id = ?", u)).isZero(); // 아직 커밋 전

        CompletableFuture<WithdrawalWriter.Result> w = CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
        String waiting = awaitWaiterBlockedBy(relayPid.get(), "(?is).*\\bfor\\s+(no\\s+key\\s+)?update\\b.*", 4_000);
        System.out.println("[y4-c20b] relay pid=" + relayPid.get() + " withdrawal waits: " + waiting);
        release.countDown();                                                            // lock_timeout 5초 안에 놓는다

        assertThat(relayRun.get(30, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        w.get(30, TimeUnit.SECONDS);
        assertNothingLeftFor(u);                                                        // 저장된 스냅샷도 CASCADE로 삭제
        assertThat(relay().runOnce().processed()).isZero();
        assertThat(rowsOf(b)).isEqualTo(bBefore);
    }

    @Test
    void scenario20cASnapshotSaveThatWaitsOnAnInFlightWithdrawalIsLost() throws Exception {
        long b = otherUserWithSnapshot();
        List<Map<String, Object>> bBefore = rowsOf(b);
        long u = forecastUser("y4-f20c@example.com");
        profileEvent(u);
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch callGo = new CountDownLatch(1);
        ForecastStageHandler h = handler(around(client, () -> {
            inCall.countDown();
            await(callGo);
        }), new ForecastConfig.Limits(20000, 8_000_000));
        CompletableFuture<OutboxRelay.TickResult> relayRun = CompletableFuture.supplyAsync(() -> relay(h).runOnce());
        await(inCall);                                                                  // 선점 커밋 뒤, 호출 직전에서 멈춤

        CountDownLatch beforeDelete = new CountDownLatch(1);
        AtomicLong withdrawalPid = new AtomicLong();
        WithdrawalTestHooks.install(withdrawalWriter, null, id -> {
            withdrawalPid.set(pid());
            beforeDelete.countDown();
            await(release);
        }, null);
        CompletableFuture<WithdrawalWriter.Result> w = CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
        await(beforeDelete);                                                            // 탈퇴가 ⓪ outbox 행·① users를 쥐고 있다

        callGo.countDown();                                                             // 실제 HTTP → 저장 ⓪ 선점 확인이 탈퇴에서 대기
        String waiting = awaitWaiterBlockedBy(withdrawalPid.get(), "(?is).*\\boutbox_events\\b.*", 10_000);
        System.out.println("[y4-c20c] withdrawal pid=" + withdrawalPid.get() + " relay save waits: " + waiting);
        release.countDown();

        w.get(30, TimeUnit.SECONDS);
        assertThat(relayRun.get(30, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.LOST);
        assertNothingLeftFor(u);
        assertThat(relay().runOnce().processed()).isZero();
        assertThat(rowsOf(b)).isEqualTo(bBefore);
    }
}
