package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;

import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link ForecastProvider} 동시성·정합성 (P5 5-7 D9·D10). HTTP 응답 직전({@code FakeForecaster.beforeRespond})에 다른 연결로
 * 데이터를 바꿔 "호출 중 변경"을 만든다. 쓰기가 없으므로 잠금 순서 테스트가 아니라 버전 재확인·재계산 상한·부작용 없음을 본다.
 */
class ForecastProviderConcurrencyIntegrationTest extends ForecastProviderTestSupport {

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(8);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    private void onCall(int call, Runnable change) {
        IntConsumer previous = FORECASTER.beforeRespond;
        FORECASTER.beforeRespond = n -> {
            previous.accept(n);
            if (n == call) {
                change.run();
            }
        };
    }

    // ================================================================== D10 세 버전·기준일 변경

    @Test
    void eachVersionOrAsOfChangeDuringTheCallDiscardsTheResponseAndRecomputesOnce() {
        record Change(String name, String sql) {
        }
        List<Change> changes = List.of(
                new Change("ledger", "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?"),
                new Change("analysis", "UPDATE users SET analysis_version = analysis_version + 1 WHERE id = ?"),
                new Change("profile", "UPDATE financial_profiles SET version = version + 1 WHERE user_id = ?"),
                new Change("asOfSameMonth", "UPDATE financial_profiles SET balance_as_of = DATE '2019-10-20', "
                        + "version = version + 1 WHERE user_id = ?"));
        for (Change c : changes) {
            FORECASTER.reset();
            long u = basicUser(c.name() + "@example.com");
            onCall(1, () -> jdbcTemplate.update(c.sql(), u));
            String before = dumpWithout(u);
            ForecastView v = available(provider().forecast(u));
            assertThat(FORECASTER.calls.get()).as(c.name()).isEqualTo(2);              // 첫 응답 폐기 + 1회 재계산
            assertThat(FORECASTER.requests.get(1).get("ledger_version").longValue())
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, u));
            assertThat(v.versionsMatchCurrent()).isTrue();
            assertThat(v.dataVersions()).isEqualTo(current(u));
            assertThat(dumpWithout(u)).isEqualTo(before);   // 조회는 쓰지 않는다 (바꾼 사용자 외 변화 없음)
        }
        // 다른 달로 기준일 변경: 두 번째 요청은 새 대상 월
        FORECASTER.reset();
        long m = basicUser("month@example.com");
        coverage(m, "2019-10-01", "2019-10-31");
        onCall(1, () -> jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2019-11-03', "
                + "version = version + 1 WHERE user_id = ?", m));
        ForecastView v = available(provider().forecast(m));
        assertThat(FORECASTER.calls.get()).isEqualTo(2);
        assertThat(FORECASTER.requests.get(0).get("as_of_date").asString()).isEqualTo("2019-10-15");
        assertThat(FORECASTER.requests.get(1).get("as_of_date").asString()).isEqualTo("2019-11-03");
        assertThat(v.requestedTargetMonth()).isEqualTo(YearMonth.parse("2019-11")).isEqualTo(v.resultTargetMonth());
        assertThat(v.basisStart()).isEqualTo(LocalDate.parse("2019-08-01"));
    }

    private ForecastView.DataVersions current(long u) {
        return jdbcTemplate.queryForObject("""
                SELECT u.ledger_version, u.analysis_version, p.version FROM users u
                  JOIN financial_profiles p ON p.user_id = u.id WHERE u.id = ?""",
                (rs, n) -> new ForecastView.DataVersions(rs.getLong(1), rs.getLong(2), rs.getLong(3)), u);
    }

    private String dumpWithout(long changedUser) {
        return jdbcTemplate.queryForList("SELECT * FROM monthly_pattern_snapshots ORDER BY 1").toString()
                + jdbcTemplate.queryForList("SELECT * FROM alerts ORDER BY 1")
                + jdbcTemplate.queryForList("SELECT * FROM outbox_events ORDER BY 1")
                + jdbcTemplate.queryForList("SELECT * FROM transactions ORDER BY 1")
                + jdbcTemplate.queryForList("SELECT * FROM users WHERE id <> ? ORDER BY 1", changedUser);
    }

    @Test
    void aSecondChangeEndsAsTemporarilyUnavailableWithoutAThirdCall() {
        long u = basicUser("twice@example.com");
        onCall(1, () -> jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u));
        onCall(2, () -> jdbcTemplate.update("UPDATE users SET analysis_version = analysis_version + 1 WHERE id = ?", u));
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.DATA_CHANGED);
        assertThat(FORECASTER.calls.get()).isEqualTo(2);
        assertThat(ForecastProvider.MAX_COMPUTATIONS).isEqualTo(2);
    }

    @Test
    void recomputationRulesApplyAgainProfileRemovedOrDataTooSmallOrInputTooLarge() {
        long gone = basicUser("gone@example.com");
        onCall(1, () -> jdbcTemplate.update("DELETE FROM financial_profiles WHERE user_id = ?", gone));
        assertThat(apiError(() -> provider().forecast(gone))).isEqualTo(ErrorCode.PROFILE_REQUIRED);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);

        FORECASTER.reset();
        long small = basicUser("small@example.com");
        onCall(1, () -> jdbcTemplate.update("""
                UPDATE financial_profiles SET balance_as_of = DATE '2020-06-01', version = version + 1
                 WHERE user_id = ?""", small));                                       // 새 기준 기간엔 관측 0일
        assertThat(apiError(() -> provider().forecast(small))).isEqualTo(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);

        FORECASTER.reset();
        long large = basicUser("large@example.com");
        snapshotRow(large, "2019-10", T0.minusSeconds(60));
        onCall(1, () -> {
            row(large, "2019-08-20", "More", 1000, "VARIABLE", false);
            jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", large);
        });
        ForecastView v = available(provider(client, new ForecastConfig.Limits(5, 8_000_000)).forecast(large));
        assertThat(v.fallbackReason()).isEqualTo(ForecastView.FallbackReason.INPUT_LIMIT);   // 6건 > 5
        assertThat(v.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(v.versionsMatchCurrent()).isFalse();                                       // 스냅샷은 옛 원장
        assertThat(FORECASTER.calls.get()).isEqualTo(1);
    }

    @Test
    void anOutageDuringTheRecomputationFallsBackWithoutAnotherPythonRequest() {
        long u = basicUser("recompute-outage@example.com");
        snapshotRow(u, "2019-10", T0.minusSeconds(60));
        onCall(1, () -> jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u));
        FORECASTER.failCalls = Set.of(2, 3);                                      // 재계산: 최초 + 클라이언트 재시도
        ForecastView v = available(provider().forecast(u));
        assertThat(v.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(FORECASTER.calls.get()).isEqualTo(3);   // 1(폐기) + 2(재계산의 HTTP 2회), 폴백 뒤 추가 없음
    }

    // ================================================================== D9 호출 중·폴백 중 분석 대기

    @Test
    void anAnalysisQueuedDuringTheCallOrBeforeTheFallbackReadIsTemporarilyUnavailable() {
        long u = basicUser("queued@example.com");
        onCall(1, () -> analysisEvent(u, OutboxEventType.ClassificationRequested));
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);

        FORECASTER.reset();
        long w = basicUser("queued-outage@example.com");
        snapshotRow(w, "2019-10", T0.minusSeconds(60));
        onCall(1, () -> analysisEvent(w, OutboxEventType.AnomalyCheckRequested));
        FORECASTER.failCalls = Set.of(1, 2);
        assertThat(unavailable(provider().forecast(w))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        assertThat(FORECASTER.calls.get()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?", w)).isEqualTo(1);
    }

    // ================================================================== HTTP 중 트랜잭션 없음

    /** 실제 HTTP를 보내는 순간의 트랜잭션 상태와 DB 세션 상태를 기록 */
    private final class Observing implements AnalyticsClient {
        final List<String> observed = new CopyOnWriteArrayList<>();

        @Override
        public ClassificationResponse classify(ClassificationRequest r) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ForecastResponse forecast(ForecastRequest r) {
            observed.add("tx=" + TransactionSynchronizationManager.isActualTransactionActive() + " readOnly="
                    + TransactionSynchronizationManager.isCurrentTransactionReadOnly() + " idleInTx="
                    + jdbcTemplate.queryForObject("""
                            SELECT count(*) FROM pg_stat_activity
                             WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()
                               AND state LIKE 'idle in transaction%'""", Integer.class));
            return client.forecast(r);
        }
    }

    @Test
    void noTransactionOrOpenDatabaseSessionDuringTheHttpCall() {
        long u = basicUser("no-tx@example.com");
        Observing obs = new Observing();
        onCall(1, () -> jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u));
        assertThat(available(provider(obs).forecast(u)).source()).isEqualTo(ForecastSource.ANALYTICS);
        assertThat(obs.observed).hasSize(2).containsOnly("tx=false readOnly=false idleInTx=0");
    }

    // ================================================================== 동시 요청·FORECAST 처리기

    @Test
    void concurrentRequestsOfTheSameAndOtherUsersAreIndependentAndWriteNothing() throws Exception {
        long a = basicUser("same@example.com");
        long b = basicUser("other@example.com");
        String before = dump();
        List<Future<ForecastOutcome>> futures = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            long u = i % 3 == 2 ? b : a;
            futures.add(pool.submit(() -> provider().forecast(u)));
        }
        long predictedA = -1;
        for (int i = 0; i < futures.size(); i++) {
            ForecastView v = available(futures.get(i).get(30, TimeUnit.SECONDS));
            assertThat(v.source()).isEqualTo(ForecastSource.ANALYTICS);
            if (i % 3 != 2) {
                predictedA = predictedA < 0 ? v.predictedMonthlyExpense() : predictedA;
                assertThat(v.predictedMonthlyExpense()).isEqualTo(predictedA);
            }
        }
        assertThat(FORECASTER.calls.get()).isEqualTo(12);   // 요청 병합 없음 (각자 1회)
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void runningTogetherWithTheForecastStageHandlerNeitherBlocksNorChangesTheResult() throws Exception {
        long u = basicUser("with-relay@example.com");
        long e = profileEvent(u);
        OutboxRelay relay = relay();
        List<Future<?>> relayRun = new CopyOnWriteArrayList<>();
        onCall(1, () -> {
            relayRun.add(pool.submit(() -> relay.runOnce()));   // provider가 응답을 기다리는 동안 처리기가 같은 사용자를 저장
            try {
                relayRun.getFirst().get(30, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
        ForecastView v = available(provider().forecast(u));
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(FORECASTER.calls.get()).isEqualTo(2);       // provider 1 + 처리기 1 (버전 변화 없음 → 재계산 없음)
        assertThat(snapshot(u, "2019-10-01").get("predicted_monthly_expense")).isEqualTo(v.predictedMonthlyExpense());
        assertThat(((Timestamp) snapshot(u, "2019-10-01").get("generated_at")).toInstant()).isEqualTo(T0);

        // 반대로 처리기 저장 직후 provider는 그 스냅샷을 폴백으로 쓸 수 있다 (같은 버전)
        openCircuit(client);
        ForecastView s = available(provider().forecast(u));
        assertThat(s.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(s.versionsMatchCurrent()).isTrue();
        assertThat(s.predictedMonthlyExpense()).isEqualTo(v.predictedMonthlyExpense());
    }
}
