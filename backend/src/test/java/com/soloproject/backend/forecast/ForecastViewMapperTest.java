package com.soloproject.backend.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastSource;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastView.AnalysisIntegrity;
import com.soloproject.backend.analysis.forecast.ForecastView.DailyAverageScope;
import com.soloproject.backend.analysis.forecast.ForecastView.DataVersions;
import com.soloproject.backend.analysis.forecast.ForecastView.FallbackReason;
import com.soloproject.backend.analysis.forecast.ForecastView.FixedItem;
import com.soloproject.backend.forecast.dto.ForecastQualityView;
import com.soloproject.backend.forecast.dto.ForecastResponseView;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * P6-2 공개 예측 DTO·오류 매핑 단위 테스트 (Spring 없음, 직접 만든 {@link ForecastView}). 기대값은 API §5.0·§5.1 계약으로 정했다.
 * 실제 HTTP 응답 검증은 {@code ForecastApiIntegrationTest}.
 */
class ForecastViewMapperTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final LocalDate AS_OF = LocalDate.of(2019, 10, 1);
    private static final YearMonth OCT = YearMonth.of(2019, 10);
    private static final Instant COMPUTED = Instant.parse("2026-12-01T01:00:00.123456Z");   // KST 10:00:00.123456
    private static final Instant GENERATED = Instant.parse("2026-11-19T19:00:12.999999Z");  // KST 11-20 04:00:12.999999
    private static final DataVersions V = new DataVersions(3, 2, 1);
    private static final List<FixedItem> SCHEDULE = List.of(new FixedItem("Mortgage Payment", 1_479_500, 2));

    /** 기본: 예시 1(ANALYTICS)과 같은 값. 바꿀 부분만 인자로 받는다 */
    private static ForecastView view(ForecastSource source, FallbackReason reason, LocalDate requestAsOf,
                                     YearMonth resultMonth, YearMonth snapshotMonth, LocalDate dataAsOf,
                                     long predicted, boolean fixedAvailable, Long fixedTotal, List<FixedItem> schedule,
                                     String average, DailyAverageScope scope, boolean lowConfidence, boolean degraded,
                                     boolean monthMatches, AnalysisIntegrity integrity, boolean refreshFailed,
                                     Instant generated, String coverage, long anomaly) {
        return new ForecastView(source, reason, requestAsOf, YearMonth.from(requestAsOf), resultMonth, snapshotMonth,
                dataAsOf, LocalDate.of(2019, 7, 1), LocalDate.of(2019, 9, 30), 3, 92, new BigDecimal(coverage), predicted,
                2_823_473, fixedAvailable, fixedTotal, schedule, new BigDecimal(average), scope, anomaly, lowConfidence,
                degraded, V, V, true, monthMatches, dataAsOf.equals(requestAsOf), false, integrity, refreshFailed,
                source == ForecastSource.SIMPLE_AVERAGE ? null : "rules-v4.1", generated, COMPUTED);
    }

    private static ForecastView analytics() {
        return view(ForecastSource.ANALYTICS, null, AS_OF, OCT, null, AS_OF, 2_839_248, true, 1_969_874L, SCHEDULE,
                "28044.30", DailyAverageScope.VARIABLE_ONLY, false, false, true, AnalysisIntegrity.OK, false, null, "1.00",
                431_154);
    }

    @Test
    void analyticsResultMapsEveryField() {
        ForecastResponseView r = ForecastViewMapper.response(analytics(), TODAY);
        assertThat(r.asOfDate()).isEqualTo(AS_OF);
        assertThat(r.targetMonth()).isEqualTo("2019-10");
        assertThat(r.resultTargetMonth()).isEqualTo("2019-10");
        assertThat(r.snapshotMonth()).isNull();
        assertThat(r.dataAsOfDate()).isEqualTo(AS_OF);
        assertThat(r.basisStart()).isEqualTo(LocalDate.of(2019, 7, 1));
        assertThat(r.basisEnd()).isEqualTo(LocalDate.of(2019, 9, 30));
        assertThat(r.observedDays()).isEqualTo(92);
        assertThat(r.coverageRatio()).isEqualTo("1.00");
        assertThat(r.predictedMonthlyExpense()).isEqualTo(2_839_248L);
        assertThat(r.resultPredictedMonthlyExpense()).isEqualTo(2_839_248L);
        assertThat(r.longTermMonthlyExpense()).isEqualTo(2_823_473L);
        assertThat(r.fixedBreakdownAvailable()).isTrue();
        assertThat(r.fixedMonthlyTotal()).isEqualTo(1_969_874L);
        assertThat(r.fixedSchedule()).containsExactly(
                new ForecastResponseView.FixedScheduleItem("Mortgage Payment", 1_479_500, 2));
        assertThat(r.dailyAverageScope()).isEqualTo("VARIABLE_ONLY");
        assertThat(r.variableDailyAverage()).isEqualTo("28044.30");
        assertThat(r.totalDailyAverage()).isNull();
        assertThat(r.anomalyTotal()).isEqualTo(431_154);
        assertThat(r.lowConfidence()).isFalse();
        assertThat(r.source()).isEqualTo("ANALYTICS");
        assertThat(r.fallbackReason()).isNull();
        assertThat(r.degraded()).isFalse();
        assertThat(r.analysisIntegrity()).isEqualTo("OK");
        assertThat(r.forecastRefreshFailed()).isFalse();
        assertThat(r.generatedAt()).isNull();
        assertThat(r.computedAt()).hasToString("2026-12-01T10:00+09:00");   // 초 단위·KST
        assertThat(r.staleBalance()).isTrue();
    }

    @Test
    void unavailableReasonsMapToTheNewPublicCodes() {
        assertThat(code(ForecastOutcome.UnavailableReason.ANALYSIS_PENDING)).isEqualTo(ErrorCode.ANALYSIS_IN_PROGRESS);
        assertThat(code(ForecastOutcome.UnavailableReason.DATA_CHANGED)).isEqualTo(ErrorCode.DATA_CHANGED);
        // 2026-12-03 P6-7d 개선 D4: 문구만 바뀌고 코드·상태는 그대로
        assertThat(ErrorCode.ANALYSIS_IN_PROGRESS.defaultMessage())
                .isEqualTo("거래 내역을 분석하고 있습니다.");   // 2026-12-18 P7-B 문구 확정
        assertThat(ErrorCode.ANALYSIS_IN_PROGRESS.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(ErrorCode.DATA_CHANGED.status()).isEqualTo(HttpStatus.CONFLICT);
        // 기존 코드 유지
        assertThat(ErrorCode.ANALYTICS_UNAVAILABLE.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(ErrorCode.AMOUNT_OUT_OF_RANGE.status()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        ForecastView v = analytics();
        assertThat(ForecastViewMapper.requireAvailable(new ForecastOutcome.Available(v))).isSameAs(v);
    }

    private static ErrorCode code(ForecastOutcome.UnavailableReason reason) {
        try {
            ForecastViewMapper.requireAvailable(new ForecastOutcome.Unavailable(reason));
        } catch (ApiException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected ApiException");
    }

    @Test
    void simpleAverageUsesTheTotalAverageAndUnknownFixedBreakdown() {
        ForecastView v = view(ForecastSource.SIMPLE_AVERAGE, FallbackReason.ANALYTICS_OUTAGE, AS_OF, OCT, null, AS_OF,
                2_891_087, false, null, List.of(), "93260.87", DailyAverageScope.TOTAL_EXPENSE, true, true, true,
                AnalysisIntegrity.OK, false, null, "1.00", 431_154);
        ForecastResponseView r = ForecastViewMapper.response(v, TODAY);
        assertThat(r.dailyAverageScope()).isEqualTo("TOTAL_EXPENSE");
        assertThat(r.totalDailyAverage()).isEqualTo("93260.87");
        assertThat(r.variableDailyAverage()).isNull();
        assertThat(r.fixedBreakdownAvailable()).isFalse();
        assertThat(r.fixedMonthlyTotal()).isNull();            // 구분 불가: 0이 아니다
        assertThat(r.fixedSchedule()).isEmpty();
        assertThat(r.source()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(r.fallbackReason()).isEqualTo("ANALYTICS_OUTAGE");
        assertThat(r.degraded()).isTrue();
        assertThat(r.lowConfidence()).isTrue();
        assertThat(r.generatedAt()).isNull();
    }

    @Test
    void realZeroAmountsStayZeroAndAreNotTurnedIntoNull() {
        ForecastView v = view(ForecastSource.ANALYTICS, null, AS_OF, OCT, null, AS_OF, 0, true, 0L, List.of(), "0.00",
                DailyAverageScope.VARIABLE_ONLY, false, false, true, AnalysisIntegrity.OK, false, null, "1.00", 0);
        ForecastResponseView r = ForecastViewMapper.response(v, TODAY);
        assertThat(r.fixedBreakdownAvailable()).isTrue();
        assertThat(r.fixedMonthlyTotal()).isZero();            // 고정비 없음 = 0
        assertThat(r.fixedSchedule()).isEmpty();
        assertThat(r.predictedMonthlyExpense()).isZero();
        assertThat(r.resultPredictedMonthlyExpense()).isZero();
        assertThat(r.variableDailyAverage()).isEqualTo("0.00");
        assertThat(r.anomalyTotal()).isZero();
    }

    @Test
    void sameMonthSnapshotKeepsTheRequestedPredictionAndShowsItsOwnDates() {
        LocalDate requestAsOf = LocalDate.of(2019, 10, 15);
        ForecastView v = view(ForecastSource.SNAPSHOT, FallbackReason.ANALYTICS_OUTAGE, requestAsOf, OCT, null, AS_OF,
                2_839_248, true, 1_969_874L, SCHEDULE, "28044.30", DailyAverageScope.VARIABLE_ONLY, false, true, true,
                AnalysisIntegrity.OK, false, GENERATED, "1.00", 431_154);
        ForecastResponseView r = ForecastViewMapper.response(v, TODAY);
        assertThat(r.snapshotMonth()).isNull();
        assertThat(r.asOfDate()).isEqualTo(requestAsOf);
        assertThat(r.dataAsOfDate()).isEqualTo(AS_OF);         // 같은 달이어도 결과 기준일은 다를 수 있다
        assertThat(r.predictedMonthlyExpense()).isEqualTo(2_839_248L);
        assertThat(r.resultPredictedMonthlyExpense()).isEqualTo(2_839_248L);
        assertThat(r.generatedAt()).hasToString("2026-11-20T04:00:12+09:00");
        assertThat(r.computedAt()).hasToString("2026-12-01T10:00+09:00");
        assertThat(r.source()).isEqualTo("SNAPSHOT");
        assertThat(r.degraded()).isTrue();
    }

    @Test
    void previousMonthSnapshotHidesTheRequestedMonthPrediction() {
        YearMonth sep = YearMonth.of(2019, 9);
        ForecastView v = view(ForecastSource.SNAPSHOT, FallbackReason.ANALYTICS_OUTAGE, AS_OF, sep, sep,
                LocalDate.of(2019, 9, 20), 2_809_874, true, 1_969_874L, SCHEDULE, "28000.00",
                DailyAverageScope.VARIABLE_ONLY, false, true, false, AnalysisIntegrity.OK, false, GENERATED, "1.00",
                214_500);
        ForecastResponseView r = ForecastViewMapper.response(v, TODAY);
        assertThat(r.targetMonth()).isEqualTo("2019-10");
        assertThat(r.resultTargetMonth()).isEqualTo("2019-09");
        assertThat(r.snapshotMonth()).isEqualTo("2019-09");
        assertThat(r.predictedMonthlyExpense()).isNull();
        assertThat(r.resultPredictedMonthlyExpense()).isEqualTo(2_809_874L);
        assertThat(r.dataAsOfDate()).isEqualTo(LocalDate.of(2019, 9, 20));
    }

    @Test
    void unresolvedIntegrityAndRefreshFailureAreIndependentOfTheSource() {
        ForecastView v = view(ForecastSource.ANALYTICS, null, AS_OF, OCT, null, AS_OF, 2_839_248, true, 1_969_874L,
                SCHEDULE, "28044.30", DailyAverageScope.VARIABLE_ONLY, false, false, true, AnalysisIntegrity.UNRESOLVED,
                true, null, "1.00", 431_154);
        ForecastResponseView r = ForecastViewMapper.response(v, TODAY);
        assertThat(r.analysisIntegrity()).isEqualTo("UNRESOLVED");
        assertThat(r.forecastRefreshFailed()).isTrue();
        assertThat(r.source()).isEqualTo("ANALYTICS");   // 실시간 분석은 성공했지만 저장 예측 갱신은 실패한 상태
        assertThat(r.degraded()).isFalse();
    }

    @Test
    void inputLimitFallbackReason() {
        ForecastView v = view(ForecastSource.SNAPSHOT, FallbackReason.INPUT_LIMIT, AS_OF, OCT, null, AS_OF, 1, true, 1L,
                List.of(), "0.01", DailyAverageScope.VARIABLE_ONLY, false, true, true, AnalysisIntegrity.OK, false,
                GENERATED, "0.50", 0);
        assertThat(ForecastViewMapper.response(v, TODAY).fallbackReason()).isEqualTo("INPUT_LIMIT");
        assertThat(ForecastViewMapper.quality(v).fallbackReason()).isEqualTo("INPUT_LIMIT");
    }

    @Test
    void decimalStringsKeepTwoPlacesWithoutReRounding() {
        assertThat(ForecastViewMapper.decimal(new BigDecimal("0.9"))).isEqualTo("0.90");
        assertThat(ForecastViewMapper.decimal(new BigDecimal("999999999999999.99"))).isEqualTo("999999999999999.99");
        assertThat(ForecastViewMapper.decimal(new BigDecimal("1E+3"))).isEqualTo("1000.00");   // 지수 표기 없음
        assertThatThrownBy(() -> ForecastViewMapper.decimal(new BigDecimal("0.005")))
                .isInstanceOf(ArithmeticException.class);   // 2자리를 넘는 값은 다시 반올림하지 않고 계약 위반
    }

    @Test
    void staleBalanceUsesTheSameThirtyFiveDayRuleAsTheProfile() {
        assertThat(ForecastViewMapper.staleBalance(TODAY.minusDays(35), TODAY)).isFalse();
        assertThat(ForecastViewMapper.staleBalance(TODAY.minusDays(36), TODAY)).isTrue();
        assertThat(ForecastViewMapper.staleBalance(TODAY, TODAY)).isFalse();
        LocalDate recent = TODAY.minusDays(35);
        ForecastView v = view(ForecastSource.ANALYTICS, null, recent, YearMonth.from(recent), null, recent, 1, true, 1L,
                List.of(), "0.01", DailyAverageScope.VARIABLE_ONLY, false, false, true, AnalysisIntegrity.OK, false, null,
                "1.00", 0);
        assertThat(ForecastViewMapper.response(v, TODAY).staleBalance()).isFalse();
        assertThat(ForecastViewMapper.response(v, TODAY.plusDays(1)).staleBalance()).isTrue();
    }

    @Test
    void qualityObjectHasTheThirteenContractFields() {
        assertThat(Arrays.stream(ForecastQualityView.class.getRecordComponents()).map(RecordComponent::getName))
                .containsExactly("source", "fallbackReason", "degraded", "lowConfidence", "dailyAverageScope",
                        "targetMonth", "resultTargetMonth", "snapshotMonth", "dataAsOfDate", "generatedAt", "computedAt",
                        "analysisIntegrity", "forecastRefreshFailed");
        ForecastQualityView q = ForecastViewMapper.quality(analytics());
        assertThat(q.targetMonth()).isEqualTo("2019-10");
        assertThat(q.computedAt()).hasToString("2026-12-01T10:00+09:00");
        // 내부 버전·분석 엔진 정보는 공개 DTO에 없다
        assertThat(Arrays.stream(ForecastResponseView.class.getRecordComponents()).map(RecordComponent::getName))
                .doesNotContain("dataVersions", "currentVersions", "versionsMatchCurrent", "targetMonthMatches",
                        "asOfDateMatches", "analysisPending", "analyticsVersion", "basisMonths");
    }
}
