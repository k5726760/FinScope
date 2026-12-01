package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.money.MoneyRounding;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 5-7 순수 정책 단위 테스트 (Spring 없음): SIMPLE_AVERAGE 계산, 스냅샷 선택·유효성, 결과 모델 계약, 공통 응답 검사.
 */
class ForecastProviderUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BigInteger MAX = ForecastResponse.MAX_SAFE_INTEGER;

    private static SimpleAverageForecast.Result simple(long t, long a, int o, int c, String month) {
        return SimpleAverageForecast.compute(BigInteger.valueOf(t), BigInteger.valueOf(a), o, c, YearMonth.parse(month));
    }

    // ================================================================== SIMPLE_AVERAGE (D1·D2·D12)

    @Nested
    class SimpleAverage {

        @Test
        void usesTheActualDaysOfTheTargetMonth() {
            // T = 9,000, O = C = 90 → 일평균 100.00
            assertThat(simple(9000, 0, 90, 90, "2019-02").predictedMonthlyExpense()).isEqualTo(2800);
            assertThat(simple(9000, 0, 90, 90, "2020-02").predictedMonthlyExpense()).isEqualTo(2900);
            assertThat(simple(9000, 0, 90, 90, "2019-04").predictedMonthlyExpense()).isEqualTo(3000);
            assertThat(simple(9000, 0, 90, 90, "2019-10").predictedMonthlyExpense()).isEqualTo(3100);
            assertThat(simple(9000, 0, 90, 90, "2019-10").dailyAverage()).isEqualByComparingTo("100.00");
            // 장기 값은 30.4375일 기준이라 대상 월과 무관
            assertThat(simple(9000, 0, 90, 90, "2019-02").longTermMonthlyExpense())
                    .isEqualTo(simple(9000, 0, 90, 90, "2019-10").longTermMonthlyExpense()).isEqualTo(3044);
        }

        @Test
        void roundsUpOnlyOnceOnTheExactQuotient() {
            assertThat(simple(30, 0, 30, 92, "2019-10").predictedMonthlyExpense()).isEqualTo(31);      // 정확히 31
            assertThat(simple(1, 0, 30, 92, "2019-10").predictedMonthlyExpense()).isEqualTo(2);        // 1.033 → 2
            assertThat(simple(1000, 0, 30, 92, "2019-10").longTermMonthlyExpense()).isEqualTo(1015);   // 1014.58 → 1015
            // 표시용 일평균(0.13)으로 다시 계산하면 0.13 × 31 = 4.03 → 5가 되지만 정확한 몫 31/8 = 3.875 → 4
            SimpleAverageForecast.Result r = simple(1, 0, 8, 92, "2019-10");
            assertThat(r.dailyAverage()).isEqualByComparingTo("0.13");
            assertThat(r.predictedMonthlyExpense()).isEqualTo(4);
        }

        @Test
        void displayValuesUseHalfUpWithTwoDecimals() {
            assertThat(simple(1, 0, 8, 92, "2019-10").dailyAverage().toPlainString()).isEqualTo("0.13");  // 0.125
            assertThat(simple(1, 0, 1, 8, "2019-10").coverageRatio().toPlainString()).isEqualTo("0.13");  // 1/8
            assertThat(simple(0, 0, 30, 92, "2019-10").coverageRatio().toPlainString()).isEqualTo("0.33");
            assertThat(simple(0, 0, 92, 92, "2019-10").coverageRatio().toPlainString()).isEqualTo("1.00");
            assertThat(MoneyRounding.DECIMAL_DISPLAY).isEqualTo(RoundingMode.HALF_UP);
            assertThat(MoneyRounding.CURRENCY_CONVERSION).isEqualTo(RoundingMode.HALF_UP);   // 기존 상수 그대로
            assertThat(MoneyRounding.EXPECTED_EXPENSE).isEqualTo(RoundingMode.UP);
            assertThat(MoneyRounding.AVAILABLE_BUDGET).isEqualTo(RoundingMode.DOWN);
        }

        @Test
        void zeroSpendAndAnomalyOnlyAreValidZeroEstimates() {
            SimpleAverageForecast.Result zero = simple(0, 0, 30, 92, "2019-10");
            assertThat(zero.predictedMonthlyExpense()).isZero();
            assertThat(zero.longTermMonthlyExpense()).isZero();
            assertThat(zero.dailyAverage().toPlainString()).isEqualTo("0.00");
            SimpleAverageForecast.Result onlyAnomaly = simple(0, 777_000, 30, 92, "2019-10");
            assertThat(onlyAnomaly.predictedMonthlyExpense()).isZero();
            assertThat(onlyAnomaly.anomalyTotal()).isEqualTo(777_000);   // 평균에서 빼고 따로
            assertThat(onlyAnomaly.withinSafeIntegerRange()).isTrue();
        }

        @Test
        void basisPeriodsOf89To92DaysAreFullyCoveredWhenEveryDayIsCollected() {
            Map<String, Integer> days = Map.of("2019-05-10", 89, "2020-05-10", 90, "2020-03-10", 91, "2019-10-01", 92);
            days.forEach((asOf, expected) -> {
                ForecastInput.Period p = ForecastInput.Period.of(LocalDate.parse(asOf), expected);
                assertThat(p.basisCalendarDays()).isEqualTo(expected);
                assertThat(SimpleAverageForecast.compute(BigInteger.TEN, BigInteger.ZERO, expected, expected,
                        p.targetMonth()).coverageRatio().toPlainString()).isEqualTo("1.00");
            });
        }

        @Test
        void safeIntegerBoundaryIsCheckedWithoutTruncation() {
            // T = 2^53 − 1, O = D = 31 → predicted = 2^53 − 1 (경계 안)
            SimpleAverageForecast.Result edge = SimpleAverageForecast.compute(MAX, BigInteger.ZERO, 31, 92,
                    YearMonth.parse("2019-10"));
            assertThat(edge.predictedMonthlyExpense()).isEqualTo(MAX);
            assertThat(edge.withinSafeIntegerRange()).isTrue();
            SimpleAverageForecast.Result over = SimpleAverageForecast.compute(MAX.add(BigInteger.ONE), BigInteger.ZERO,
                    31, 92, YearMonth.parse("2019-10"));
            assertThat(over.predictedMonthlyExpense()).isEqualTo(MAX.add(BigInteger.ONE));   // 자르지 않음
            assertThat(over.withinSafeIntegerRange()).isFalse();
            // 허용 단건 최대 999,999,999,999원: 9,007건은 안, 9,008건은 밖 (O = D = 31)
            BigInteger one = BigInteger.valueOf(MoneyRounding.MAX_INPUT_AMOUNT);
            assertThat(SimpleAverageForecast.compute(one.multiply(BigInteger.valueOf(9007)), BigInteger.ZERO, 31, 92,
                    YearMonth.parse("2019-10")).withinSafeIntegerRange()).isTrue();
            assertThat(SimpleAverageForecast.compute(one.multiply(BigInteger.valueOf(9008)), BigInteger.ZERO, 31, 92,
                    YearMonth.parse("2019-10")).withinSafeIntegerRange()).isFalse();
            assertThat(SimpleAverageForecast.compute(BigInteger.ZERO, MAX.add(BigInteger.ONE), 31, 92,
                    YearMonth.parse("2019-10")).withinSafeIntegerRange()).isFalse();   // 이상 지출 합도 공개 금액
        }

        @Test
        void rejectsImpossibleInputs() {
            assertThatThrownBy(() -> simple(-1, 0, 30, 92, "2019-10")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> simple(0, -1, 30, 92, "2019-10")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> simple(0, 0, 0, 92, "2019-10")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> simple(0, 0, 93, 92, "2019-10")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ================================================================== 스냅샷 선택 (D3~D6)

    static final Instant NOW = Instant.parse("2026-11-27T03:00:00.123456Z");
    static final ForecastView.DataVersions CURRENT = new ForecastView.DataVersions(5, 3, 2);

    static JsonNode schedule(String json) {
        return JSON.readTree(json);
    }

    /** 유효한 기본 행 (대상 월 2019-10) */
    static SnapshotSelector.Candidate row(String month, UnaryOperator<Map<String, Object>> edit) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("target", LocalDate.parse(month + "-01"));
        m.put("asOf", LocalDate.parse(month + "-15"));
        m.put("ledger", 5L);
        m.put("analysis", 3L);
        m.put("profile", 2L);
        m.put("fixed", 100L);
        m.put("avg", new BigDecimal("10.00"));
        m.put("predicted", 410L);
        m.put("schedule", schedule("[{\"name\":\"Rent\",\"amount\":100,\"billing_day\":5}]"));
        m.put("anomaly", 0L);
        m.put("basis", 3);
        m.put("observed", 89);
        m.put("low", false);
        m.put("version", "rules-v4.1");
        m.put("generated", NOW.minus(Duration.ofDays(1)));
        m.put("longTerm", 405L);
        m.put("coverage", new BigDecimal("1.00"));
        m = edit.apply(m);
        return new SnapshotSelector.Candidate(1, (LocalDate) m.get("target"), (LocalDate) m.get("asOf"),
                (long) m.get("ledger"), (long) m.get("analysis"), (long) m.get("profile"), (Long) m.get("fixed"),
                (BigDecimal) m.get("avg"), (Long) m.get("predicted"), (JsonNode) m.get("schedule"),
                (Long) m.get("anomaly"), (Integer) m.get("basis"), (Integer) m.get("observed"), (Boolean) m.get("low"),
                (String) m.get("version"), (Instant) m.get("generated"), (Long) m.get("longTerm"),
                (BigDecimal) m.get("coverage"));
    }

    static SnapshotSelector.Rejection check(UnaryOperator<Map<String, Object>> edit) {
        return SnapshotSelector.check(row("2019-10", edit), CURRENT, NOW, new ArrayList<>());
    }

    static Map<String, Object> put(Map<String, Object> m, String k, Object v) {
        m.put(k, v);
        return m;
    }

    @Nested
    class Snapshots {

        @Test
        void validityIsThirtyFiveDaysInclusiveAndNeverInTheFuture() {
            assertThat(check(m -> put(m, "generated", NOW.minus(Duration.ofDays(35))))).isNull();          // 정확히 35일
            assertThat(check(m -> put(m, "generated", NOW.minus(Duration.ofDays(35)).minusNanos(1000))))
                    .isEqualTo(SnapshotSelector.Rejection.EXPIRED);                                           // 35일 + 1µs
            assertThat(check(m -> put(m, "generated", NOW))).isNull();                                       // = now
            assertThat(check(m -> put(m, "generated", NOW.plusNanos(1000))))
                    .isEqualTo(SnapshotSelector.Rejection.FUTURE_GENERATED_AT);                               // 허용 오차 없음
            assertThat(check(m -> put(m, "generated", null))).isEqualTo(SnapshotSelector.Rejection.INVALID_VALUES);
            // 기준일이 아주 과거여도 최근 생성이면 유효 (유효 기간은 generated_at 기준)
            assertThat(SnapshotSelector.check(row("2019-10", m -> m), CURRENT, NOW, new ArrayList<>())).isNull();
        }

        @Test
        void legacyRowsWithoutV4ValuesAreExcludedWithoutRestoring() {
            assertThat(check(m -> put(put(m, "longTerm", null), "coverage", null)))
                    .isEqualTo(SnapshotSelector.Rejection.LEGACY_INCOMPLETE);
            assertThat(check(m -> put(m, "coverage", null))).isEqualTo(SnapshotSelector.Rejection.LEGACY_INCOMPLETE);
            assertThat(check(m -> put(m, "longTerm", null))).isEqualTo(SnapshotSelector.Rejection.LEGACY_INCOMPLETE);
        }

        @Test
        void eachVersionIsComparedSeparatelyAndNoneMayBeAheadOfTheCurrentOne() {
            assertThat(check(m -> put(m, "ledger", 6L))).isEqualTo(SnapshotSelector.Rejection.VERSION_AHEAD);
            assertThat(check(m -> put(m, "analysis", 4L))).isEqualTo(SnapshotSelector.Rejection.VERSION_AHEAD);
            assertThat(check(m -> put(m, "profile", 3L))).isEqualTo(SnapshotSelector.Rejection.VERSION_AHEAD);
            // 사전식 비교라면 (4, 9, 9) < (5, 3, 2)라 통과하겠지만 analysis·profile이 앞서 있으므로 제외
            assertThat(check(m -> put(put(put(m, "ledger", 4L), "analysis", 9L), "profile", 9L)))
                    .isEqualTo(SnapshotSelector.Rejection.VERSION_AHEAD);
            assertThat(check(m -> put(put(put(m, "ledger", 0L), "analysis", 0L), "profile", 0L))).isNull();  // 오래됨: 허용
            assertThat(check(m -> put(m, "ledger", -1L))).isEqualTo(SnapshotSelector.Rejection.INVALID_VALUES);
        }

        @Test
        void storedValuesMustSatisfyThePublicContract() {
            List<UnaryOperator<Map<String, Object>>> bad = List.of(
                    m -> put(m, "predicted", -1L),
                    m -> put(m, "fixed", MAX.longValueExact() + 1),
                    m -> put(m, "anomaly", null),
                    m -> put(m, "longTerm", Long.MAX_VALUE),
                    m -> put(m, "avg", new BigDecimal("10.0")),
                    m -> put(m, "avg", new BigDecimal("-1.00")),
                    m -> put(m, "avg", new BigDecimal("1000000000000000.00")),
                    m -> put(m, "coverage", new BigDecimal("1.01")),
                    m -> put(m, "coverage", new BigDecimal("0.9")),
                    m -> put(m, "observed", 29),
                    m -> put(m, "observed", 93),                      // 2019-10의 기준 기간(07~09)은 92일
                    m -> put(m, "basis", 2),
                    m -> put(m, "asOf", LocalDate.parse("2019-11-01")),
                    m -> put(m, "version", "r".repeat(21)),
                    m -> put(m, "version", " "),
                    m -> put(m, "low", null),
                    m -> put(m, "schedule", null),
                    m -> put(m, "schedule", schedule("{}")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":100}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":\"100\",\"billing_day\":5}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"\",\"amount\":100,\"billing_day\":5}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":0,\"billing_day\":5}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":1000000000000,\"billing_day\":5}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":100,\"billing_day\":32}]")),
                    m -> put(m, "schedule", schedule("[{\"name\":\"Rent\",\"amount\":100,\"billing_day\":5,\"x\":1}]")));
            for (int i = 0; i < bad.size(); i++) {
                assertThat(check(bad.get(i))).as("case %d", i).isEqualTo(SnapshotSelector.Rejection.INVALID_VALUES);
            }
            assertThat(check(m -> put(m, "observed", 92))).isNull();
            assertThat(check(m -> put(m, "observed", 30))).isNull();
            assertThat(check(m -> put(m, "version", "😀".repeat(20)))).isNull();   // 문자 수 기준
            assertThat(check(m -> put(m, "schedule", schedule("[]")))).isNull();   // 정식 예측의 고정비 없음
            List<ForecastView.FixedItem> out = new ArrayList<>();
            assertThat(SnapshotSelector.check(row("2019-10", m -> m), CURRENT, NOW, out)).isNull();
            assertThat(out).containsExactly(new ForecastView.FixedItem("Rent", 100, 5));
        }

        @Test
        void selectsTheRequestedMonthThenExactlyThePreviousMonthOnly() {
            YearMonth oct = YearMonth.parse("2019-10");
            SnapshotSelector.Candidate same = row("2019-10", m -> m);
            SnapshotSelector.Candidate prev = row("2019-09", m -> m);
            SnapshotSelector.Candidate twoBefore = row("2019-08", m -> m);
            SnapshotSelector.Candidate future = row("2019-11", m -> m);
            assertThat(SnapshotSelector.select(List.of(prev, same), oct, CURRENT, NOW).chosen().row()).isSameAs(same);
            assertThat(SnapshotSelector.select(List.of(prev), oct, CURRENT, NOW).chosen().row()).isSameAs(prev);
            assertThat(SnapshotSelector.select(List.of(twoBefore, future), oct, CURRENT, NOW).chosen()).isNull();
            // 같은 달 행을 쓸 수 없으면 직전 달을 확인한다
            for (UnaryOperator<Map<String, Object>> broken : List.<UnaryOperator<Map<String, Object>>>of(
                    m -> put(m, "generated", NOW.minus(Duration.ofDays(36))),
                    m -> put(put(m, "longTerm", null), "coverage", null),
                    m -> put(m, "ledger", 99L),
                    m -> put(m, "generated", NOW.plusSeconds(1)),
                    m -> put(m, "schedule", null))) {
                SnapshotSelector.Selection s = SnapshotSelector.select(List.of(row("2019-10", broken), prev), oct,
                        CURRENT, NOW);
                assertThat(s.chosen().row()).isSameAs(prev);
                assertThat(s.rejected()).containsOnlyKeys(oct);
            }
            SnapshotSelector.Selection none = SnapshotSelector.select(List.of(
                    row("2019-10", m -> put(m, "ledger", 99L)), row("2019-09", m -> put(m, "coverage", null))), oct,
                    CURRENT, NOW);
            assertThat(none.chosen()).isNull();
            assertThat(none.rejected()).containsEntry(oct, SnapshotSelector.Rejection.VERSION_AHEAD)
                    .containsEntry(oct.minusMonths(1), SnapshotSelector.Rejection.LEGACY_INCOMPLETE);
            // 연도 경계: 2020-01의 직전 달은 2019-12
            assertThat(SnapshotSelector.select(List.of(row("2019-12", m -> m)), YearMonth.parse("2020-01"), CURRENT,
                    NOW).chosen()).isNotNull();
        }
    }

    // ================================================================== 결과 모델 (D2·D3·D5)

    static ForecastView view(ForecastSource source, ForecastView.FallbackReason reason, boolean sameMonth,
                             boolean fixedAvailable, boolean low, boolean degraded) {
        YearMonth req = YearMonth.parse("2019-10");
        YearMonth result = sameMonth ? req : req.minusMonths(1);
        ForecastView.DataVersions v = new ForecastView.DataVersions(1, 1, 1);
        return new ForecastView(source, reason, LocalDate.parse("2019-10-15"), req, result,
                source == ForecastSource.SNAPSHOT && !sameMonth ? result : null, result.atDay(15), result.atDay(1),
                result.atEndOfMonth(), 3, 90, new BigDecimal("1.00"), 100, 101, fixedAvailable,
                fixedAvailable ? 10L : null, List.of(), new BigDecimal("3.00"),
                source == ForecastSource.SIMPLE_AVERAGE ? ForecastView.DailyAverageScope.TOTAL_EXPENSE
                        : ForecastView.DailyAverageScope.VARIABLE_ONLY, 0, low, degraded, v, v, true, sameMonth,
                sameMonth, false, ForecastView.AnalysisIntegrity.OK, false,
                source == ForecastSource.SIMPLE_AVERAGE ? null : "rules-v4.1",
                source == ForecastSource.SNAPSHOT ? NOW : null, NOW);
    }

    @Nested
    class ResultModel {

        @Test
        void sourceDegradedAndLowConfidenceAreSeparate() {
            assertThat(view(ForecastSource.ANALYTICS, null, true, true, true, false).lowConfidence()).isTrue();
            assertThat(view(ForecastSource.SNAPSHOT, ForecastView.FallbackReason.ANALYTICS_OUTAGE, true, true, false,
                    true).lowConfidence()).isFalse();   // 품질 높은 스냅샷: degraded지만 low 아님
            assertThatThrownBy(() -> view(ForecastSource.SNAPSHOT, ForecastView.FallbackReason.ANALYTICS_OUTAGE, true,
                    true, false, false)).isInstanceOf(IllegalArgumentException.class);   // 폴백은 항상 degraded
            assertThatThrownBy(() -> view(ForecastSource.ANALYTICS, ForecastView.FallbackReason.INPUT_LIMIT, true,
                    true, false, false)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> view(ForecastSource.SNAPSHOT, null, true, true, false, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void simpleAverageHasNoFixedBreakdownAndIsAlwaysLowConfidence() {
            ForecastView s = view(ForecastSource.SIMPLE_AVERAGE, ForecastView.FallbackReason.ANALYTICS_OUTAGE, true,
                    false, true, true);
            assertThat(s.fixedBreakdownAvailable()).isFalse();
            assertThat(s.fixedMonthlyTotal()).isNull();
            assertThat(s.fixedSchedule()).isEmpty();
            assertThat(s.dailyAverageScope()).isEqualTo(ForecastView.DailyAverageScope.TOTAL_EXPENSE);
            assertThatThrownBy(() -> view(ForecastSource.SIMPLE_AVERAGE, ForecastView.FallbackReason.ANALYTICS_OUTAGE,
                    true, false, false, true)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> view(ForecastSource.SIMPLE_AVERAGE, ForecastView.FallbackReason.ANALYTICS_OUTAGE,
                    true, true, true, true)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void aPreviousMonthSnapshotIsNotTheRequestedMonthsForecast() {
            ForecastView prev = view(ForecastSource.SNAPSHOT, ForecastView.FallbackReason.ANALYTICS_OUTAGE, false, true,
                    false, true);
            assertThat(prev.snapshotMonth()).isEqualTo(YearMonth.parse("2019-09"));
            assertThat(prev.requestedTargetMonth()).isEqualTo(YearMonth.parse("2019-10"));
            assertThat(prev.resultTargetMonth()).isEqualTo(YearMonth.parse("2019-09"));
            assertThat(prev.predictedForRequestedMonth()).isEmpty();
            assertThat(view(ForecastSource.SNAPSHOT, ForecastView.FallbackReason.ANALYTICS_OUTAGE, true, true, false,
                    true).predictedForRequestedMonth()).hasValue(100);
        }

        @Test
        void versionsAreComparedComponentWise() {
            ForecastView.DataVersions a = new ForecastView.DataVersions(2, 0, 0);
            ForecastView.DataVersions b = new ForecastView.DataVersions(1, 9, 9);
            assertThat(a.anyAhead(b)).isTrue();
            assertThat(b.anyAhead(a)).isTrue();
            assertThat(a.sameAs(b)).isFalse();
            assertThat(a.sameAs(new ForecastView.DataVersions(2, 0, 0))).isTrue();
        }
    }

    // ================================================================== 공통 응답 검사 (D11)

    private static ForecastResponse response(BigInteger amount, String version, String daily, String coverage) {
        return new ForecastResponse(version, 1, 1, 1, LocalDate.parse("2019-10-01"), "2019-10", amount, amount, amount,
                new BigDecimal(daily), List.of(), amount, 92, new BigDecimal(coverage), false);
    }

    @Test
    void sharedResponseChecksReportTheFirstViolationInTheFiveSixOrder() {
        assertThat(ForecastResponseChecks.check(response(MAX, "rules-v4.1", "28044.30", "1.00"))).isEmpty();
        assertThat(ForecastResponseChecks.check(response(MAX.add(BigInteger.ONE), "r".repeat(21), "-1.00", "2.00")))
                .contains(ForecastResponseChecks.Violation.AMOUNT_OUT_OF_SAFE_RANGE);
        assertThat(ForecastResponseChecks.check(response(BigInteger.ONE, "r".repeat(21), "-1.00", "2.00")))
                .contains(ForecastResponseChecks.Violation.ANALYTICS_VERSION_TOO_LONG);
        assertThat(ForecastResponseChecks.check(response(BigInteger.ONE, "v", "1000000000000000.00", "2.00")))
                .contains(ForecastResponseChecks.Violation.DAILY_AVERAGE_OUT_OF_RANGE);
        assertThat(ForecastResponseChecks.check(response(BigInteger.ONE, "v", "1.000", "1.00")))
                .contains(ForecastResponseChecks.Violation.DAILY_AVERAGE_OUT_OF_RANGE);
        assertThat(ForecastResponseChecks.check(response(BigInteger.ONE, "v", "1.00", "1.01")))
                .contains(ForecastResponseChecks.Violation.COVERAGE_RATIO_OUT_OF_RANGE);
        assertThat(ForecastResponseChecks.check(response(BigInteger.ONE, "v", "1.00", "1.000")))
                .contains(ForecastResponseChecks.Violation.COVERAGE_RATIO_OUT_OF_RANGE);
    }
}
