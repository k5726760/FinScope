package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;

import tools.jackson.databind.JsonNode;

/**
 * {@link ForecastProvider} 통합 테스트 (테스트 전용 DB + WireMock 가짜 예측기, P5 5-7). 응답은 받은 요청으로 독립 오라클이 계산한다.
 * 오류별 폴백 전환, 입력 한도, 스냅샷 선택(실제 행), 단순 평균 SQL, 조회 부작용 없음을 확인한다.
 */
class ForecastProviderIntegrationTest extends ForecastProviderTestSupport {

    // ================================================================== ANALYTICS 정상

    @Test
    void analyticsSendsTheSameEligibleRequestAsFiveSixAndReturnsTheOracleValuesWithoutWriting() {
        long u = basicUser("p1@example.com");
        long refunded = row(u, "2019-08-12", "Food", 7_000, "VARIABLE", false);
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);
        row(u, "2019-06-30", "Food", 1_000, "VARIABLE", false);
        String before = dump();

        ForecastView v = available(provider().forecast(u));
        assertThat(dump()).isEqualTo(before);                 // 저장·알림·이벤트·버전 변화 없음
        assertThat(FORECASTER.calls.get()).isEqualTo(1);
        JsonNode req = lastRequest();
        Set<Long> ids = new HashSet<>();
        req.get("transactions").forEach(t -> ids.add(t.get("transaction_id").longValue()));
        assertThat(ids).hasSize(5).doesNotContain(refunded);
        ForecastOracle.Expected e = expectedFrom(req);
        assertThat(v.source()).isEqualTo(ForecastSource.ANALYTICS);
        assertThat(v.fallbackReason()).isNull();
        assertThat(v.degraded()).isFalse();
        assertThat(v.predictedMonthlyExpense()).isEqualTo(e.predicted());
        assertThat(v.longTermMonthlyExpense()).isEqualTo(e.longTerm());
        assertThat(v.fixedMonthlyTotal()).isEqualTo(e.fixedTotal()).isEqualTo(520_000L);
        assertThat(v.dailyAverage().toPlainString()).isEqualTo(e.dailyAverage());
        assertThat(v.coverageRatio().toPlainString()).isEqualTo(e.coverage());
        assertThat(v.anomalyTotal()).isEqualTo(900_000);
        assertThat(v.lowConfidence()).isEqualTo(e.lowConfidence());
        assertThat(v.fixedSchedule()).containsExactly(new ForecastView.FixedItem("Rent", 520_000, 5));
        assertThat(v.dailyAverageScope()).isEqualTo(ForecastView.DailyAverageScope.VARIABLE_ONLY);
        assertThat(v.requestedAsOfDate()).isEqualTo(LocalDate.parse("2019-10-15"));
        assertThat(v.requestedTargetMonth()).isEqualTo(YearMonth.parse("2019-10")).isEqualTo(v.resultTargetMonth());
        assertThat(v.basisStart()).isEqualTo(LocalDate.parse("2019-07-01"));
        assertThat(v.basisEnd()).isEqualTo(LocalDate.parse("2019-09-30"));
        assertThat(v.observedDays()).isEqualTo(92);
        assertThat(v.snapshotMonth()).isNull();
        assertThat(v.versionsMatchCurrent() && v.targetMonthMatches() && v.asOfDateMatches()).isTrue();
        assertThat(v.analysisPending()).isFalse();
        assertThat(v.analyticsVersion()).isEqualTo("rules-v4.1");
        assertThat(v.generatedAt()).isNull();
        assertThat(v.computedAt()).isEqualTo(T0);

        // 같은 데이터로 5-6 FORECAST 처리기가 저장한 스냅샷과 일치한다 (같은 요청 구성)
        profileEvent(u);
        relay().runOnce();
        assertThat(lastRequest().get("transactions")).isEqualTo(req.get("transactions"));
        Map<String, Object> s = snapshot(u, "2019-10-01");
        assertThat(s.get("predicted_monthly_expense")).isEqualTo(v.predictedMonthlyExpense());
        assertThat(s.get("long_term_monthly_expense")).isEqualTo(v.longTermMonthlyExpense());
        assertThat(((BigDecimal) s.get("variable_daily_average")).toPlainString())
                .isEqualTo(v.dailyAverage().toPlainString());
    }

    @Test
    void profileObservationAndZeroSpendPreconditionsMatchFiveSix() {
        long none = user("p2a@example.com");
        coverage(none, "2019-07-01", "2019-09-30");
        assertThat(apiError(() -> provider().forecast(none))).isEqualTo(ErrorCode.PROFILE_REQUIRED);

        long short29 = user("p2b@example.com");
        profile(short29, "2019-10-15");
        coverage(short29, "2019-09-02", "2019-09-30");                         // 29일
        row(short29, "2019-09-10", "Food", 1000, "VARIABLE", false);
        assertThat(apiError(() -> provider().forecast(short29))).isEqualTo(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);
        assertThat(FORECASTER.calls.get()).isZero();                           // HTTP 없음

        long zero = user("p2c@example.com");
        profile(zero, "2019-10-15");
        coverage(zero, "2019-09-01", "2019-09-30");                            // 30일, 거래 0건
        ForecastView v = available(provider().forecast(zero));
        assertThat(v.source()).isEqualTo(ForecastSource.ANALYTICS);
        assertThat(v.predictedMonthlyExpense()).isZero();
        assertThat(v.observedDays()).isEqualTo(30);
        assertThat(lastRequest().get("transactions").size()).isZero();
    }

    // ================================================================== D9 분석 대기
    @Test
    void pendingClassifyOrAnomalyMakesTheForecastTemporarilyUnavailableWithoutHttpButForecastAndDeadDoNot() {
        long u = basicUser("p3@example.com");
        snapshotRow(u, "2019-10", T0.minusSeconds(60));   // 스냅샷이 있어도 장애가 아니므로 폴백하지 않는다
        long cls = analysisEvent(u, OutboxEventType.ClassificationRequested);
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        jdbcTemplate.update("UPDATE outbox_events SET next_retry_at = ? WHERE id = ?",
                Timestamp.from(T0.plus(Duration.ofHours(5))), cls);           // 미래 재시도도 대기
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PROCESSING', claim_token = gen_random_uuid(), "
                + "locked_until = ? WHERE id = ?", Timestamp.from(T0.plusSeconds(120)), cls);
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        jdbcTemplate.update("UPDATE outbox_events SET status = 'DEAD', claim_token = NULL, locked_until = NULL WHERE id = ?",
                cls);
        long anomaly = analysisEvent(u, OutboxEventType.AnomalyCheckRequested);
        assertThat(unavailable(provider().forecast(u))).isEqualTo(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING);
        assertThat(FORECASTER.calls.get()).isZero();

        jdbcTemplate.update("UPDATE outbox_events SET status = 'DEAD' WHERE id = ?", anomaly);   // DEAD는 막지 않는다
        profileEvent(u);                                                    // ForecastRequested 대기도 막지 않는다
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.ANALYTICS);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);
        assertThat(new ForecastOutcome.Unavailable(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING).defaultErrorCode())
                .isEqualTo(ErrorCode.ANALYTICS_UNAVAILABLE);
    }

    // ================================================================== D8 폴백하지 않는 오류

    @Test
    void rejectionsContractViolationsAndConfigurationErrorsAreNotHiddenByAFallback() {
        long u = basicUser("p4@example.com");
        snapshotRow(u, "2019-10", T0.minusSeconds(60));   // 쓸 수 있는 스냅샷이 있어도 쓰지 않는다
        String before = dump();
        record Case(int status, String code, AnalyticsFailureKind kind) {
        }
        for (Case c : List.of(new Case(400, "INVALID_REQUEST", AnalyticsFailureKind.INVALID_REQUEST),
                new Case(401, "UNAUTHORIZED", AnalyticsFailureKind.UNAUTHORIZED),
                new Case(404, "NOT_FOUND", AnalyticsFailureKind.CONTRACT_VIOLATION),
                new Case(409, "X", AnalyticsFailureKind.CONTRACT_VIOLATION))) {
            FORECASTER.reset();
            FORECASTER.statusOverride = c.status();
            FORECASTER.errorCode = c.code();
            assertThatThrownBy(() -> provider().forecast(u)).isInstanceOfSatisfying(AnalyticsException.class,
                    e -> assertThat(e.kind()).isEqualTo(c.kind()));
            assertThat(FORECASTER.calls.get()).as("status %d no retry", c.status()).isEqualTo(1);
        }
        FORECASTER.reset();
        FORECASTER.statusOverride = 422;
        FORECASTER.errorCode = "INSUFFICIENT_TRANSACTION_DATA";
        assertThat(apiError(() -> provider().forecast(u))).isEqualTo(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);

        List<java.util.function.UnaryOperator<tools.jackson.databind.node.ObjectNode>> broken = List.of(
                r -> { r.remove("coverage_ratio"); return r; },
                r -> r.put("ledger_version", 999),
                r -> r.put("variable_daily_average", "1.234"),
                r -> r.put("analytics_version", "r".repeat(21)),
                r -> r.put("variable_daily_average", "1000000000000000.00"),
                r -> r.put("coverage_ratio", "1.01"));
        for (var m : broken) {
            FORECASTER.reset();
            FORECASTER.mutate = m;
            assertThatThrownBy(() -> provider().forecast(u)).isInstanceOfSatisfying(AnalyticsException.class,
                    e -> assertThat(e.kind()).isEqualTo(AnalyticsFailureKind.CONTRACT_VIOLATION));
            assertThat(FORECASTER.calls.get()).isEqualTo(1);
        }
        FORECASTER.reset();
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{not json")));
        assertThatThrownBy(() -> provider().forecast(u)).isInstanceOfSatisfying(AnalyticsException.class,
                e -> assertThat(e.kind()).isEqualTo(AnalyticsFailureKind.CONTRACT_VIOLATION));
        resetAll();

        HttpAnalyticsClient noToken = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + server.port(),
                "", Duration.ofSeconds(1), Duration.ofSeconds(2),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
        assertThatThrownBy(() -> provider(noToken).forecast(u)).isInstanceOfSatisfying(AnalyticsException.Usage.class,
                e -> assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.NOT_CONFIGURED));
        // 호출자가 트랜잭션을 열고 부르면 DB에 접근하기 전에 막는다
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> provider().forecast(u)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("inside a database transaction");
        assertThat(FORECASTER.calls.get()).isZero();
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void amountsBeyondTheSafeIntegerRangeAre422EvenWithoutAFallback() {
        long u = basicUser("p5@example.com");
        snapshotRow(u, "2019-10", T0.minusSeconds(60));
        FORECASTER.mutate = r -> r.put("predicted_monthly_expense", 9_007_199_254_740_992L);
        assertThat(apiError(() -> provider().forecast(u))).isEqualTo(ErrorCode.AMOUNT_OUT_OF_RANGE);
        // AGENTS §9.3: 1조 원 거래 9,008건 (실제 오라클 결과가 2^53을 넘음)
        long big = user("p5b@example.com");
        profile(big, "2019-10-15");
        coverage(big, "2019-07-01", "2019-07-31");
        bigRows(big, 9008, "2019-07-01");
        FORECASTER.reset();
        assertThat(apiError(() -> provider().forecast(big))).isEqualTo(ErrorCode.AMOUNT_OUT_OF_RANGE);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);
        openCircuit(client);                                                // 단순 평균도 같은 기준
        assertThat(apiError(() -> provider().forecast(big))).isEqualTo(ErrorCode.AMOUNT_OUT_OF_RANGE);
    }

    protected void bigRows(long u, int n, String date) {
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, 'CSV', ?, 'Big', 'big', 999999999999, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT',
                       md5(g::text || ?) || md5(g::text) FROM generate_series(1, ?) g""", u, LocalDate.parse(date),
                UUID.randomUUID().toString(), n);
    }

    // ================================================================== 장애 폴백·HTTP 횟수

    @Test
    void outagesFallBackOnceAndNeverRepeatThePythonRequest() throws Exception {
        long u = basicUser("p6@example.com");
        long snap = snapshotRow(u, "2019-10", T0.minusSeconds(60));

        FORECASTER.failCalls = Set.of(1, 2);                                // 5xx 두 번 (최초 + 클라이언트 재시도 1회)
        ForecastView v = available(provider().forecast(u));
        assertThat(v.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(v.fallbackReason()).isEqualTo(ForecastView.FallbackReason.ANALYTICS_OUTAGE);
        assertThat(FORECASTER.calls.get()).isEqualTo(2);

        FORECASTER.reset();                                                 // 타임아웃 (read 300ms)
        FORECASTER.beforeRespond = n -> sleep(800);
        assertThat(available(provider(newClient(Duration.ofMillis(300))).forecast(u)).source())
                .isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(FORECASTER.calls.get()).isEqualTo(2);

        FORECASTER.reset();                                                 // 연결 거부 (닫힌 포트)
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        HttpAnalyticsClient refused = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + closed,
                "fake-token", Duration.ofSeconds(1), Duration.ofSeconds(2),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
        assertThat(available(provider(refused).forecast(u)).source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(refused.retry().getMetrics().getNumberOfFailedCallsWithRetryAttempt()).isEqualTo(1);

        FORECASTER.reset();                                                 // 서킷 OPEN: HTTP 0건
        openCircuit(client);
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(FORECASTER.calls.get()).isZero();

        FORECASTER.reset();                                                 // 첫 시도 실패 뒤 서킷 OPEN: 재시도 차단
        HttpAnalyticsClient c = newClient(Duration.ofSeconds(2));
        FORECASTER.failCalls = Set.of(1);
        FORECASTER.beforeRespond = n -> c.circuitBreaker().transitionToOpenState();
        assertThat(available(provider(c).forecast(u)).source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(FORECASTER.calls.get()).isEqualTo(1);

        // 스냅샷이 없으면 단순 평균
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE id = ?", snap);
        FORECASTER.reset();
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        assertThat(FORECASTER.calls.get()).isZero();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ================================================================== D7 입력 한도

    @Test
    void inputOverTheLimitsFallsBackWithoutHttpUsingTheEstimateOrTheActualSize() {
        long u = basicUser("p7@example.com");
        snapshotRow(u, "2019-10", T0.minusSeconds(60));
        ForecastView byCount = available(provider(client, new ForecastConfig.Limits(4, 8_000_000)).forecast(u));
        assertThat(byCount.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(byCount.fallbackReason()).isEqualTo(ForecastView.FallbackReason.INPUT_LIMIT);
        assertThat(available(provider(client, new ForecastConfig.Limits(5, 8_000_000)).forecast(u)).source())
                .isEqualTo(ForecastSource.ANALYTICS);                          // 정확히 한도는 허용
        assertThat(FORECASTER.calls.get()).isEqualTo(1);

        long w = user("p7b@example.com");                                     // 추정은 한도 안, 실제 직렬화는 밖
        profile(w, "2019-10-15");
        coverage(w, "2019-07-01", "2019-09-30");
        row(w, "2019-08-10", "\u0001".repeat(150), 1000, "VARIABLE", false);   // 제어 문자는 JSON에서 6바이트
        long est = reader.estimate(w, ForecastInput.Period.of(LocalDate.parse("2019-10-15"), 92))[1];
        assertThat(est).isLessThan(1500);
        FORECASTER.reset();
        ForecastView byBytes = available(provider(client, new ForecastConfig.Limits(20000, 1500)).forecast(w));
        assertThat(byBytes.source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        assertThat(byBytes.fallbackReason()).isEqualTo(ForecastView.FallbackReason.INPUT_LIMIT);
        assertThat(byBytes.predictedMonthlyExpense()).isEqualTo(337);         // ⌈1000 × 31 ÷ 92⌉
        assertThat(FORECASTER.calls.get()).isZero();
    }

    // ================================================================== 스냅샷 선택 (실제 행)

    @Test
    void snapshotSelectionUsesRealRowsWithTheBoundariesAndOwnership() {
        long u = basicUser("p8@example.com");
        long other = basicUser("p8o@example.com");
        snapshotRow(other, "2019-10", T0.minusSeconds(60));                 // 다른 사용자 행은 보지 않는다
        openCircuit(client);
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);

        long same = snapshotRow(u, "2019-10", T0.minus(Duration.ofDays(35)));   // 정확히 35일
        ForecastView v = available(provider().forecast(u));
        assertThat(v.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(v.generatedAt()).isEqualTo(T0.minus(Duration.ofDays(35)));
        assertThat(v.predictedMonthlyExpense()).isEqualTo(525_880);
        assertThat(v.longTermMonthlyExpense()).isEqualTo(525_774);
        assertThat(v.fixedSchedule()).containsExactly(new ForecastView.FixedItem("Rent", 520_000, 5));
        assertThat(v.dataAsOfDate()).isEqualTo(LocalDate.parse("2019-10-10"));
        assertThat(v.asOfDateMatches()).isFalse();                            // 같은 달, 다른 기준일
        assertThat(v.targetMonthMatches()).isTrue();
        assertThat(v.snapshotMonth()).isNull();
        assertThat(v.versionsMatchCurrent()).isTrue();                        // 0·0·0 = 지금
        assertThat(v.degraded()).isTrue();
        assertThat(v.lowConfidence()).isFalse();                              // 저장값 그대로

        clock.set(T0.plusNanos(1000));                                        // 35일 + 1µs → 직전 월도 없으면 단순 평균
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        long prev = snapshotRow(u, "2019-09", T0.minusSeconds(60));
        ForecastView p = available(provider().forecast(u));
        assertThat(p.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(p.snapshotMonth()).isEqualTo(YearMonth.parse("2019-09")).isEqualTo(p.resultTargetMonth());
        assertThat(p.requestedTargetMonth()).isEqualTo(YearMonth.parse("2019-10"));
        assertThat(p.predictedForRequestedMonth()).isEmpty();
        assertThat(p.basisStart()).isEqualTo(LocalDate.parse("2019-06-01"));
        assertThat(p.basisEnd()).isEqualTo(LocalDate.parse("2019-08-31"));

        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE id IN (?, ?)", same, prev);
        snapshotRow(u, "2019-08", T0.minusSeconds(60));                       // 2개월 전
        snapshotRow(u, "2019-11", T0.minusSeconds(60));                       // 미래 대상 월
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ?", u);

        snapshotRow(u, "2019-10", "2019-10-10", new long[] {0, 0, 0}, T0.plusNanos(2000), true, "[]");   // 미래 생성
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ?", u);

        // V4 이전 행(두 값 NULL)은 제외하고 고치지 않는다
        long legacy = snapshotRow(u, "2019-10", "2019-10-10", new long[] {0, 0, 0}, T0.minusSeconds(60), false, "[]");
        assertThat(available(provider().forecast(u)).source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        assertThat(jdbcTemplate.queryForObject("SELECT long_term_monthly_expense IS NULL AND coverage_ratio IS NULL "
                + "FROM monthly_pattern_snapshots WHERE id = ?", Boolean.class, legacy)).isTrue();
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ?", u);

        // 손상된 일정 JSON·음수 금액·현재보다 큰 버전은 그 행만 제외하고 직전 월을 본다
        snapshotRow(u, "2019-09", T0.minusSeconds(60));
        for (String bad : List.of(
                "UPDATE monthly_pattern_snapshots SET fixed_schedule = '[{\"name\":\"R\",\"amount\":\"1\",\"billing_day\":5}]'",
                "UPDATE monthly_pattern_snapshots SET predicted_monthly_expense = -5",
                "UPDATE monthly_pattern_snapshots SET ledger_version = 99")) {
            long s = snapshotRow(u, "2019-10", T0.minusSeconds(60));
            jdbcTemplate.update(bad + " WHERE id = ?", s);
            ForecastView r = available(provider().forecast(u));
            assertThat(r.resultTargetMonth()).as(bad).isEqualTo(YearMonth.parse("2019-09"));
            jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE id = ?", s);
        }

        // 오래된 데이터 버전은 degraded로 허용하되 일치하지 않음을 표시한다
        jdbcTemplate.update("UPDATE users SET ledger_version = 3 WHERE id = ?", u);
        ForecastView old = available(provider().forecast(u));
        assertThat(old.source()).isEqualTo(ForecastSource.SNAPSHOT);
        assertThat(old.versionsMatchCurrent()).isFalse();
        assertThat(old.dataVersions()).isEqualTo(new ForecastView.DataVersions(0, 0, 0));
        assertThat(old.currentVersions()).isEqualTo(new ForecastView.DataVersions(3, 0, 0));
        assertThat(FORECASTER.calls.get()).isZero();
    }

    // ================================================================== SIMPLE_AVERAGE SQL (D1·D2)

    @Test
    void simpleAverageAggregatesEligibleSpendWithAnomaliesSeparatedAndNoFixedBreakdown() {
        long u = user("p9@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-08-15");
        coverage(u, "2019-08-01", "2019-09-10");                            // 겹치는 기간은 한 번
        row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        row(u, "2019-09-09", "Misc", 5_000, "UNCLASSIFIED", false);
        row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);             // 이상 지출: A
        row(u, "2019-09-01", "Gift", 100_000, "VARIABLE", true);
        long refunded = row(u, "2019-08-12", "Food", 7_000, "VARIABLE", false);
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, is_excluded, exclusion_reason, row_fingerprint) VALUES (?, 'CSV', DATE '2019-08-01',
                    'card', 'card', 99000, 'EXPENSE', 'Credit Card Payment', TRUE, 'CARD_PAYMENT', md5('c') || md5('d'))""", u);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, row_fingerprint) VALUES (?, 'CSV', DATE '2019-08-01', 'pay', 'pay', 3000000,
                    'INCOME', 'Paycheck', md5('i') || md5('j'))""", u);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, is_excluded, exclusion_reason, deleted_at, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2019-09-20', 'del', 'del', 1500, 'EXPENSE', 'Shopping', 'VARIABLE', TRUE,
                    'MANUAL_DELETED', now(), md5('e') || md5('f'))""", u);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2019-09-25', 'cash', 'cash', 2000, 'EXPENSE', 'Shopping', 'VARIABLE',
                    'DEFAULT', md5('g') || md5('h'))""", u);                     // 수동 거래일: 관측 +1, T에 포함
        row(u, "2019-06-30", "Food", 1_000, "VARIABLE", false);               // 기준 기간 밖
        row(u, "2019-10-02", "Food", 1_000, "VARIABLE", false);
        long other = basicUser("p9o@example.com");                            // 다른 사용자 거래는 섞이지 않는다
        assertThat(other).isNotEqualTo(u);
        openCircuit(client);
        String before = dump();

        ForecastView v = available(provider().forecast(u));
        assertThat(dump()).isEqualTo(before);
        // O = 07-01~09-10 (72일) + 09-25 (1일) = 73, T = 500,000 + 12,345 + 5,000 + 2,000 = 519,345, A = 1,000,000
        BigInteger t = BigInteger.valueOf(519_345);
        assertThat(v.observedDays()).isEqualTo(73);
        assertThat(v.source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        assertThat(v.fallbackReason()).isEqualTo(ForecastView.FallbackReason.ANALYTICS_OUTAGE);
        assertThat(v.predictedMonthlyExpense()).isEqualTo(ForecastOracle.ceilDiv(t.multiply(BigInteger.valueOf(31)),
                BigInteger.valueOf(73)).longValueExact()).isEqualTo(220_544);
        assertThat(v.longTermMonthlyExpense()).isEqualTo(ForecastOracle.ceilDiv(t.multiply(BigInteger.valueOf(304375)),
                BigInteger.valueOf(73 * 10000)).longValueExact());
        assertThat(v.dailyAverage().toPlainString()).isEqualTo("7114.32");    // 519,345 ÷ 73 = 7114.315…
        assertThat(v.coverageRatio().toPlainString()).isEqualTo("0.79");      // 73 ÷ 92
        assertThat(v.anomalyTotal()).isEqualTo(1_000_000);
        assertThat(v.lowConfidence()).isTrue();
        assertThat(v.degraded()).isTrue();
        assertThat(v.fixedBreakdownAvailable()).isFalse();
        assertThat(v.fixedMonthlyTotal()).isNull();
        assertThat(v.fixedSchedule()).isEmpty();
        assertThat(v.dailyAverageScope()).isEqualTo(ForecastView.DailyAverageScope.TOTAL_EXPENSE);
        assertThat(v.analyticsVersion()).isNull();
        assertThat(v.generatedAt()).isNull();
        assertThat(v.computedAt()).isEqualTo(T0);
        assertThat(v.versionsMatchCurrent()).isTrue();

        // 이상 지출만 있는 기간: 0원 정상 추정
        long a = user("p9a@example.com");
        profile(a, "2019-10-15");
        coverage(a, "2019-07-01", "2019-09-30");
        row(a, "2019-08-11", "Party", 900_000, "VARIABLE", true);
        ForecastView onlyAnomaly = available(provider().forecast(a));
        assertThat(onlyAnomaly.predictedMonthlyExpense()).isZero();
        assertThat(onlyAnomaly.anomalyTotal()).isEqualTo(900_000);
        // 관측 부족 판정은 입력 한도(폴백 사유) 판정보다 먼저다: 29일이면 한도가 1이어도 422
        long s = user("p9s@example.com");
        profile(s, "2019-10-15");
        coverage(s, "2019-09-02", "2019-09-30");
        assertThat(apiError(() -> provider(client, new ForecastConfig.Limits(1, 1)).forecast(s)))
                .isEqualTo(ErrorCode.INSUFFICIENT_TRANSACTION_DATA);
    }

    @Test
    void theSimpleAverageQueryIsOneAggregateOverTheBasisPeriod() {
        long u = basicUser("p10@example.com");
        ForecastFallbackReader.Totals t = tx.execute(s -> fallbackReader.totals(u, LocalDate.parse("2019-07-01"),
                LocalDate.parse("2019-09-30")));
        assertThat(t.averaged()).isEqualTo(BigInteger.valueOf(500_000 + 520_000 + 12_345 + 5_000));
        assertThat(t.anomaly()).isEqualTo(BigInteger.valueOf(900_000));
        // PostgreSQL sum(bigint)은 numeric: 2^53을 넘는 합도 정확히 받는다 (long으로 먼저 바꾸지 않음)
        long big = user("p10b@example.com");
        bigRows(big, 9_300, "2019-08-01");
        BigInteger sum = tx.execute(s -> fallbackReader.totals(big, LocalDate.parse("2019-07-01"),
                LocalDate.parse("2019-09-30"))).averaged();
        assertThat(sum).isEqualTo(BigInteger.valueOf(999_999_999_999L).multiply(BigInteger.valueOf(9_300)));
        assertThat(jdbcTemplate.queryForObject("SELECT pg_typeof(sum(amount_krw))::text FROM transactions WHERE user_id = ?",
                String.class, big)).isEqualTo("numeric");
    }
}
