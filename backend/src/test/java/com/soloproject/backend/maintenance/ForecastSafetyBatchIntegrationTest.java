package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analysis.forecast.ForecastView;

/**
 * 04:00 안전 배치·알림 보강 (P5 5-8 M7·M8·N5·§10·§11). 사유 판정·28일 경계·35일 유지, 선행 조건 사전 제외, 복구 한도 우회 방지,
 * 같은 상태 반복 방지, 후보 기아 방지, 같은 사용자 동시 실행, FORECAST 실패와 독립적인 알림 보강.
 */
class ForecastSafetyBatchIntegrationTest extends MaintenanceTestSupport {

    private static final ForecastSafetyBatch.Limits ALL = new ForecastSafetyBatch.Limits(2000, 500, 200);

    @Autowired private ForecastSafetyBatch batch;

    private long eligible(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u);
        return u;
    }

    private List<String> reasons(long u) {
        return jdbcTemplate.queryForList("SELECT payload ->> 'reason' FROM outbox_events WHERE user_id = ? "
                + "AND payload ->> 'trigger' = 'SAFETY_BATCH' ORDER BY id", String.class, u);
    }

    private ForecastSafetyBatch.RunResult run() {
        return batch.runOnce(ALL, 500, () -> true);
    }

    @Test
    void reasonsCoverMissingInvalidMismatchAsOfAndTheTwentyEightDayBoundary() {
        long missing = eligible("m@example.com");
        long legacy = eligible("l@example.com");
        snapshot(legacy, "2019-10", "2019-10-15", 0, 0, 0, T0.minus(Duration.ofDays(1)), false, "[]");
        long mismatch = eligible("v@example.com");
        snapshot(mismatch, "2019-10", "2019-10-15", 0, 0, 0, T0.minus(Duration.ofDays(1)), true, "[]");
        jdbcTemplate.update("UPDATE users SET ledger_version = 3 WHERE id = ?", mismatch);
        long asOf = eligible("a@example.com");
        snapshot(asOf, "2019-10", "2019-10-10", T0.minus(Duration.ofDays(1)));
        long aged = eligible("g@example.com");
        snapshot(aged, "2019-10", "2019-10-15", T0.minus(Duration.ofDays(28)));          // 정확히 28일: 갱신
        long fresh = eligible("f@example.com");
        snapshot(fresh, "2019-10", "2019-10-15", T0.minus(Duration.ofDays(28)).plusNanos(1000));   // 28일 − 1µs
        long expired = eligible("e@example.com");
        snapshot(expired, "2019-10", "2019-10-15", T0.minus(Duration.ofDays(36)));      // 35일 넘음(폴백 무효)

        ForecastSafetyBatch.RunResult r = run();
        assertThat(reasons(missing)).containsExactly("SNAPSHOT_MISSING");
        assertThat(reasons(legacy)).containsExactly("SNAPSHOT_INVALID");
        assertThat(reasons(mismatch)).containsExactly("VERSION_MISMATCH");
        assertThat(reasons(asOf)).containsExactly("AS_OF_CHANGED");
        assertThat(reasons(aged)).containsExactly("SNAPSHOT_AGED");
        assertThat(reasons(expired)).containsExactly("SNAPSHOT_AGED");
        assertThat(reasons(fresh)).isEmpty();
        assertThat(r.created()).isEqualTo(6);
        String p = jdbcTemplate.queryForObject("SELECT payload::text FROM outbox_events WHERE user_id = ?", String.class,
                missing);
        assertThat(p).contains("\"target_month\": \"2019-10\"", "\"as_of_date\": \"2019-10-15\"", "\"ledger_version\": 0");
    }

    @Test
    void preconditionsAreCheckedBeforeCreatingAndRecoveryLimitsAreNotBypassed() {
        long noData = user("n@example.com");
        profile(noData, "2019-10-15");                                                   // 관측 0일: 이벤트를 만들지 않는다
        long pending = eligible("p@example.com");
        event(pending, "ClassificationRequested", "PENDING", "{\"trigger\":\"MANUAL_CREATED\"}");
        long manual = eligible("x@example.com");
        UUID dead = event(manual, "ForecastRequested", "DEAD", "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":0}");
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    status, failed_at, failed_at_source, hold_reason, created_at, updated_at)
                VALUES (?, ?, 'ForecastRequested', 'ForecastRequested', ?, 'MANUAL', now(), 'RECORDED',
                    'INPUT_TOO_LARGE', now(), now())""", dead, manual, dead);             // 자동 복구 불가
        long unswept = eligible("u@example.com");
        event(unswept, "ForecastRequested", "DEAD", "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":0}");
        long ok = eligible("ok@example.com");

        run();
        for (long u : List.of(noData, pending, manual, unswept)) {
            assertThat(reasons(u)).as("user %d", u).isEmpty();
        }
        assertThat(reasons(ok)).containsExactly("SNAPSHOT_MISSING");
    }

    @Test
    void theSameStateIsNotRequestedAgainWithinTwentyEightDays() {
        long u = eligible("r@example.com");
        run();
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = now() WHERE user_id = ?", u);
        clock.advance(Duration.ofDays(1));
        run();
        assertThat(reasons(u)).hasSize(1);                                               // 끝나도 스냅샷이 없는 상태 반복 방지
        jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2019-10-16', version = version + 1 "
                + "WHERE user_id = ?", u);                                               // 상태가 바뀌면 다시
        run();
        assertThat(reasons(u)).hasSize(2);
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = now() WHERE user_id = ?", u);
        clock.set(T0.plus(Duration.ofDays(1)).plus(Duration.ofDays(28)).plusNanos(1000));
        run();
        assertThat(reasons(u)).hasSize(3);                                               // 28일이 지나면 다시
    }

    @Test
    void usersThatKeepFailingIndividualChecksDoNotStarveLaterEligibleUsers() {
        Set<Long> good = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            long u = user("s" + i + "@example.com");
            profile(u, "2019-10-15");
            if (i % 3 == 2) {
                coverage(u);                                                             // 4명만 관측 충분
                good.add(u);
            }
        }
        ForecastSafetyBatch.Limits small = new ForecastSafetyBatch.Limits(5, 500, 2);    // 검사 상한 5 < 후보 12
        Set<Long> done = new HashSet<>();
        for (int day = 0; day < 15 && done.size() < good.size(); day++) {
            ForecastSafetyBatch.RunResult r = batch.runOnce(small, 0, () -> true);
            assertThat(r.inspected()).isLessThanOrEqualTo(5);
            done.addAll(jdbcTemplate.queryForList("SELECT DISTINCT user_id FROM outbox_events", Long.class));
            clock.advance(Duration.ofDays(1));
        }
        assertThat(done).containsExactlyInAnyOrderElementsOf(good);
    }

    @Test
    void twoWorkersOnTheSameUserCreateOneEvent() throws Exception {
        long u = eligible("c@example.com");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> f = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                f.add(pool.submit(() -> {
                    go.await();
                    return new TransactionTemplate(transactionManager).execute(s -> batch.safetyUser(u));
                }));
            }
            go.countDown();
            int created = 0;
            for (Future<Boolean> x : f) {
                created += Boolean.TRUE.equals(x.get(30, TimeUnit.SECONDS)) ? 1 : 0;
            }
            assertThat(created).isEqualTo(1);
            assertThat(reasons(u)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ================================================================== 알림 보강

    private long anomaly(long userId, String date) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, is_anomaly, anomaly_reason, anomaly_score,
                    row_fingerprint)
                VALUES (?, 'CSV', ?, 'Big', 'big', 900000, 'EXPENSE', 'Food', 'VARIABLE', 'DEFAULT', TRUE, 'Z_SCORE', ?, ?)
                RETURNING id""", Long.class, userId, LocalDate.parse(date), new BigDecimal("3.100"),
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    @Test
    void anomalyAlertsAreBackfilledIndependentlyOfForecastFailuresButNotOverPendingOrUnresolvedAnalysis() {
        long forecastOnly = eligible("b1@example.com");
        long t1 = anomaly(forecastOnly, "2019-10-12");
        anomaly(forecastOnly, "2019-10-01");                                             // 7일 범위 밖
        event(forecastOnly, "ForecastRequested", "DEAD", "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":0}");
        long waiting = eligible("b2@example.com");
        anomaly(waiting, "2019-10-12");
        event(waiting, "ClassificationRequested", "PENDING", "{\"trigger\":\"MANUAL_CREATED\"}");
        long unresolved = eligible("b3@example.com");
        anomaly(unresolved, "2019-10-12");
        event(unresolved, "AnomalyCheckRequested", "DEAD", "{\"trigger\":\"USER_OVERRIDE\"}");

        ForecastSafetyBatch.RunResult r = run();
        assertThat(r.alertsCreated()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT transaction_id FROM alerts", Long.class)).containsExactly(t1);
        assertThat(run().alertsCreated()).isZero();                                     // 다시 돌려도 중복 없음
        assertThat(ForecastView.AnalysisIntegrity.values()).hasSize(2);
    }
}
