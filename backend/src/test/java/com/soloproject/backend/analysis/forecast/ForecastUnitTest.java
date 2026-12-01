package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.profile.domain.PayCycle;

import tools.jackson.databind.json.JsonMapper;

/** FORECAST 순수 규칙 (DB·HTTP 없음, P5 5-6): 기준 기간, 페이로드, 응답 범위, 일일 예산, 메시지, 기존 401 정책 */
class ForecastUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ForecastInputReader READER = new ForecastInputReader(null, null);
    private static final String UUID1 = "0b8f6c2e-1c1d-4d3e-9f00-5a2b3c4d5e6f";

    private static LocalDate d(String s) {
        return LocalDate.parse(s);
    }

    // ================================================================== 기준 기간

    @Test
    void basisPeriodIsTheThreeMonthsBeforeTheMonthOfAsOf() {
        Object[][] cases = {
                {"2019-10-15", "2019-10", "2019-07-01", "2019-09-30", 92},   // 월 중간
                {"2019-10-31", "2019-10", "2019-07-01", "2019-09-30", 92},   // 월말: 다음 달이 아니다
                {"2019-10-01", "2019-10", "2019-07-01", "2019-09-30", 92},   // 데모 기준일 (과거)
                {"2020-01-05", "2020-01", "2019-10-01", "2019-12-31", 92},   // 연도 경계
                {"2020-03-10", "2020-03", "2019-12-01", "2020-02-29", 91},   // 윤년 2월 포함
                {"2019-05-20", "2019-05", "2019-02-01", "2019-04-30", 89},   // 89일 기간
                {"2020-02-29", "2020-02", "2019-11-01", "2020-01-31", 92}};
        for (Object[] c : cases) {
            ForecastInput.Period p = ForecastInput.Period.of(d((String) c[0]), 0);
            assertThat(p.targetMonth()).as("%s", c[0]).isEqualTo(YearMonth.parse((String) c[1]));
            assertThat(p.basisStart()).isEqualTo(d((String) c[2]));
            assertThat(p.basisEnd()).isEqualTo(d((String) c[3]));
            assertThat(p.basisCalendarDays()).isEqualTo(c[4]);
        }
        // 같은 달 안의 기준일 변경은 대상 월·기준 기간이 같고, 다른 달로 바뀌면 둘 다 바뀐다
        assertThat(ForecastInput.Period.of(d("2019-10-02"), 0).basisStart())
                .isEqualTo(ForecastInput.Period.of(d("2019-10-30"), 0).basisStart());
        assertThat(ForecastInput.Period.of(d("2019-11-01"), 0).basisStart()).isEqualTo(d("2019-08-01"));
    }

    // ================================================================== 페이로드 (F1)

    @Test
    void payloadContractPerTrigger() {
        ForecastInput.Source p = READER.parse(JSON.readTree("{\"trigger\":\"PROFILE_CREATED\",\"profile_version\":0}"));
        assertThat(p.sourceTrigger()).isEqualTo("PROFILE_CREATED");
        assertThat(p.diagnostics()).containsEntry("profile_version", 0L);
        ForecastInput.Source a = READER.parse(JSON.readTree("""
                {"trigger":"ANOMALY_CHECKED","source_trigger":"CSV_IMPORTED","source_event_id":"%s","import_id":3,
                 "coverage_expanded":true,"period_start":"2019-05-01","period_end":"2019-05-31",
                 "analyzed_ledger_version":4,"analysis_version_after":2,"changed_count":0,"_relay":{}}""".formatted(UUID1)));
        assertThat(a.sourceEventId()).isEqualTo(UUID1);
        assertThat(a.diagnostics()).containsEntry("import_id", 3L).containsEntry("coverage_expanded", true)
                .containsEntry("analyzed_ledger_version", 4L);
        assertThatCode(() -> READER.parse(JSON.readTree("""
                {"trigger":"ANOMALY_CHECKED","source_trigger":"USER_OVERRIDE","source_event_id":"%s",
                 "analyzed_ledger_version":4,"analysis_version_after":2,"changed_count":1}""".formatted(UUID1))))
                .doesNotThrowAnyException();
        String base = "\"source_event_id\":\"" + UUID1 + "\",\"analyzed_ledger_version\":1,\"analysis_version_after\":1,"
                + "\"changed_count\":0";
        String[] bad = {"[]", "{}", "{\"trigger\":\"CLASSIFIED\"}", "{\"trigger\":\"PROFILE_UPDATED\"}",
                "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":-1}",
                "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":\"1\"}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"WHAT\"," + base + "}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"MANUAL_CREATED\",\"source_event_id\":\"x\","
                        + "\"analyzed_ledger_version\":1,\"analysis_version_after\":1,\"changed_count\":0}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"MANUAL_CREATED\",\"source_event_id\":\"" + UUID1 + "\"}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"CSV_IMPORTED\"," + base + "}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"MANUAL_CREATED\",\"import_id\":1," + base + "}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"CSV_IMPORTED\",\"import_id\":1,"
                        + "\"coverage_expanded\":\"yes\"," + base + "}",
                "{\"trigger\":\"ANOMALY_CHECKED\",\"source_trigger\":\"CSV_IMPORTED\",\"import_id\":1,"
                        + "\"period_start\":\"2019-02-30\"," + base + "}"};
        for (String s : bad) {
            assertThatThrownBy(() -> READER.parse(JSON.readTree(s))).as(s)
                    .isInstanceOf(ForecastInputReader.InvalidPayloadException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("WHAT", "yes", "2019-02-30"));
        }
    }

    // ================================================================== 응답 범위 (F12·정밀도)

    private static ForecastResponse response(BigInteger amount, String version, String daily, String coverage) {
        return new ForecastResponse(version, 1, 1, 1, d("2019-10-01"), "2019-10", amount, amount, amount,
                new BigDecimal(daily), List.of(), amount, 92, new BigDecimal(coverage), false);
    }

    private static OutboxErrorCode code(ForecastResponse r) {
        try {
            ForecastStageHandler.validate(r);
            return null;
        } catch (StageFailure f) {
            return f.code();
        }
    }

    @Test
    void responseRangesAreCheckedWithoutTruncation() {
        BigInteger max = ForecastResponse.MAX_SAFE_INTEGER;
        assertThat(code(response(max, "rules-v4.1", "28044.30", "1.00"))).isNull();
        assertThat(code(response(BigInteger.ZERO, "rules-v4.1", "0.00", "0.00"))).isNull();   // 관측된 지출 0원
        assertThat(code(response(max.add(BigInteger.ONE), "rules-v4.1", "1.00", "1.00")))
                .isEqualTo(OutboxErrorCode.FORECAST_OUT_OF_RANGE);
        assertThat(code(response(BigInteger.valueOf(-1), "rules-v4.1", "1.00", "1.00")))
                .isEqualTo(OutboxErrorCode.FORECAST_OUT_OF_RANGE);
        assertThat(code(response(BigInteger.TEN, "a".repeat(20), "1.00", "1.00"))).isNull();
        assertThat(code(response(BigInteger.TEN, "a".repeat(21), "1.00", "1.00")))
                .isEqualTo(OutboxErrorCode.CONTRACT_VIOLATION);
        assertThat(code(response(BigInteger.TEN, "😀".repeat(20), "1.00", "1.00"))).isNull();   // 문자 수 기준
        assertThat(code(response(BigInteger.TEN, "v", "999999999999999.99", "1.00"))).isNull();   // NUMERIC(17,2) 최대
        assertThat(code(response(BigInteger.TEN, "v", "1000000000000000.00", "1.00")))
                .isEqualTo(OutboxErrorCode.FORECAST_OUT_OF_RANGE);
        assertThat(code(response(BigInteger.TEN, "v", "1.00", "1.01"))).isEqualTo(OutboxErrorCode.CONTRACT_VIOLATION);
        assertThatThrownBy(() -> ForecastStageHandler.validate(response(BigInteger.TEN, "a".repeat(21), "1.00", "1.00")))
                .hasMessageContaining("CONTRACT_VIOLATION");
        StageFailure f = new StageFailure(OutboxErrorCode.CONTRACT_VIOLATION, "ANALYTICS_VERSION_TOO_LONG");
        assertThat(OutboxFailurePolicy.lastError(f.code(), f.detail())).isEqualTo("CONTRACT_VIOLATION:ANALYTICS_VERSION_TOO_LONG");
    }

    // ================================================================== 일일 예산 (F9)

    @Test
    void dailyBudgetRules() {
        BigInteger fixed = BigInteger.valueOf(1_000_000);
        // MONTHLY: (3,000,000 − 1,000,000 − 500,000) ÷ 30 = 50,000
        assertThat(DailyBudget.daily(PayCycle.MONTHLY, 3_000_000, fixed, 500_000, YearMonth.of(2019, 11))).isEqualTo(50_000);
        // BIWEEKLY 환산 월급: 1,000,001 × 26 ÷ 12 = 2,166,668.83 → 2,166,668 (버림)
        assertThat(PayCycle.BIWEEKLY.monthlyIncome(1_000_001)).isEqualTo(2_166_668);
        assertThat(DailyBudget.daily(PayCycle.BIWEEKLY, 1_000_001, BigInteger.ZERO, 0, YearMonth.of(2019, 1)))
                .isEqualTo(2_166_668 / 31);
        // 월 일수 28·29·30·31, 일일 예산 버림
        long available = 1_000_000;
        int[][] months = {{2019, 2, 28}, {2020, 2, 29}, {2019, 4, 30}, {2019, 5, 31}};
        for (int[] m : months) {
            assertThat(DailyBudget.daily(PayCycle.MONTHLY, available, BigInteger.ZERO, 0, YearMonth.of(m[0], m[1])))
                    .isEqualTo(available / m[2]);
        }
        assertThat(DailyBudget.daily(PayCycle.MONTHLY, 100, BigInteger.ZERO, 0, YearMonth.of(2019, 5))).isEqualTo(3);
        // 예산 0: 같거나 적자
        assertThat(DailyBudget.daily(PayCycle.MONTHLY, 1_000, BigInteger.valueOf(600), 400, YearMonth.of(2019, 5))).isZero();
        assertThat(DailyBudget.daily(PayCycle.MONTHLY, 1_000, BigInteger.valueOf(9_000), 0, YearMonth.of(2019, 5))).isZero();
        // 큰 값도 넘치지 않는다
        assertThat(DailyBudget.daily(PayCycle.MONTHLY, Long.MAX_VALUE, ForecastResponse.MAX_SAFE_INTEGER, 0,
                YearMonth.of(2019, 5))).isEqualTo((Long.MAX_VALUE - ForecastResponse.MAX_SAFE_INTEGER.longValue()) / 31);
        assertThatThrownBy(() -> DailyBudget.daily(PayCycle.MONTHLY, -1, BigInteger.ZERO, 0, YearMonth.of(2019, 5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void budgetMessageHasNoDescriptionAndFits() {
        String m = BudgetAlertWriter.message(d("2019-10-03"), 120_000, 50_000);
        assertThat(m).isEqualTo("일일 예산을 초과했습니다: 2019-10-03 지출 120,000원, 예산 50,000원");
        String longest = BudgetAlertWriter.message(d("2019-10-03"), ForecastResponse.MAX_SAFE_INTEGER.longValue(),
                Long.MAX_VALUE);
        assertThat(longest.codePointCount(0, longest.length())).isLessThanOrEqualTo(BudgetAlertWriter.MESSAGE_MAX);
    }

    // ================================================================== 기존 오류 정책 유지

    @Test
    void existingRejectionPoliciesAreUnchanged() {
        OutboxFailurePolicy policy = new OutboxFailurePolicy(OutboxProperties.defaults(), () -> 0);
        OutboxFailurePolicy.Fail unauthorized = (OutboxFailurePolicy.Fail) policy.classify(new AnalyticsException.Rejected(
                AnalyticsFailureKind.UNAUTHORIZED, "/internal/v1/forecasts", "r", 401, "UNAUTHORIZED", List.of()));
        assertThat(unauthorized.code()).isEqualTo(OutboxErrorCode.UNAUTHORIZED);
        assertThat(policy.next(unauthorized, 0).dead()).isFalse();   // 401은 일반 실패·재시도 (즉시 DEAD 아님)
        OutboxFailurePolicy.Fail invalid = (OutboxFailurePolicy.Fail) policy.classify(new AnalyticsException.Rejected(
                AnalyticsFailureKind.INVALID_REQUEST, "/internal/v1/forecasts", "r", 400, "INVALID_REQUEST", List.of()));
        assertThat(policy.next(invalid, 0).dead()).isTrue();
        assertThat(OutboxErrorCode.FORECAST_OUT_OF_RANGE.permanent()).isTrue();
        assertThat(OutboxErrorCode.INPUT_TOO_LARGE.permanent()).isTrue();
    }
}
