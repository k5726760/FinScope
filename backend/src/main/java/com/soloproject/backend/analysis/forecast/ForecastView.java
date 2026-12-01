package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * {@link ForecastProvider}의 내부 예측 결과 (P5 5-7). 외부 API 응답(API §5.1)이 아니다: 필드 이름·null·표시 방법은 P6에서 정한다.
 * <p>
 * <b>요청</b>과 <b>실제 결과</b>를 구분한다.
 * <ul>
 *   <li>{@link #requestedAsOfDate}·{@link #requestedTargetMonth}: 지금 프로필 기준일과 그 달 (요청 기준).</li>
 *   <li>{@link #resultTargetMonth}·{@link #dataAsOfDate}: 결과가 실제로 예측한 달과 그 결과를 만든 기준일. 직전 월 스냅샷이면
 *       요청 월과 다르다. 이때 {@link #predictedMonthlyExpense}는 <b>직전 월 일수로 계산된 참고값</b>이며 요청 월의 예상 지출이 아니다.
 *       요청 월 값이 필요하면 {@link #predictedForRequestedMonth()}를 쓴다(다르면 비어 있음). 런웨이·일일 예산·대시보드에서 직전 월
 *       스냅샷을 쓰는 범위는 P6에서 별도로 정한다(D3).</li>
 * </ul>
 * <b>일평균의 범위</b>({@link #dailyAverageScope}): ANALYTICS·SNAPSHOT은 변동비만의 일평균이고 고정비는 {@link #fixedSchedule}로 따로
 * 있다. SIMPLE_AVERAGE는 고정비를 포함한 전체 적격 지출 일평균이고 고정비 내역은 계산할 수 없다
 * ({@code fixedBreakdownAvailable = false}, {@code fixedMonthlyTotal = null}, 빈 일정). 이때 런웨이는 일평균만 차감하고 고정비를 다시
 * 차감하지 않는다(SPEC §1.4, D2). 빈 일정은 "고정비 없음"이 아니다.
 * <p>
 * <b>품질·최신성</b>: {@code degraded}(정식 실시간 분석이 아님)와 {@code lowConfidence}(입력 데이터 품질)는 다른 뜻이다.
 * {@code versionsMatchCurrent}는 결과의 세 데이터 버전이 지금 버전과 각각 같은지만 뜻하고 분석 대기 여부를 섞지 않는다. 세 버전이 같고
 * 분석 대기가 없어도 미해결 DEAD 분석이 반영됐다고 보장하지 않는다(5-8).
 *
 * @param fallbackReason       폴백한 이유 (ANALYTICS면 null)
 * @param snapshotMonth        직전 대상 월 스냅샷일 때 그 달 (SPEC §1.4 ②), 그 밖에는 null
 * @param basisStart           결과의 기준 기간 시작 (결과 대상 월 기준)
 * @param coverageRatio        수집 비율 (소수 2자리)
 * @param fixedMonthlyTotal    고정비 합 (계산할 수 없으면 null)
 * @param dailyAverage         일평균 (소수 2자리), 범위는 {@code dailyAverageScope}
 * @param dataVersions         결과를 만든 데이터 버전
 * @param currentVersions      결과를 반환하기 직전에 읽은 지금 버전
 * @param analysisPending      지금 끝나지 않은 CLASSIFY·ANOMALY가 있는가. D9에 따라 대기 중이면 결과를 주지 않으므로 반환된 결과에서는
 *                             항상 false다(P6 계약을 위해 따로 둔다)
 * @param analysisIntegrity    분석 정합성 (5-8 N3). {@code UNRESOLVED}면 미해결 CLASSIFY·ANOMALY 실패(아직 스윕되지 않은 DEAD,
 *                             복구 대기·진행·수동 필요·한도 소진, 후속 분석 단계 실패 포함)가 있어 <b>정상적인 확정 예측으로 쓰면 안 된다</b>
 *                             (런웨이·일일 예산·대시보드에서 신뢰할 수 있는 예측으로 쓰지 않는다, P6 인계). 결과는 차단하지 않고 표시만 한다.
 *                             세 버전 일치 여부·degraded·lowConfidence와 별개다
 * @param forecastRefreshFailed FORECAST(스냅샷 갱신) 단계만 실패해 복구 대기·수동 필요·한도 소진이거나 확인 요청을 모두 쓴 상태.
 *                             실시간 ANALYTICS 성공과 다른 개념이다(세 버전이 같아도 저장된 스냅샷 갱신은 실패했을 수 있다)
 * @param analyticsVersion     분석 규칙 버전 (SIMPLE_AVERAGE는 null: 만들지 않는다)
 * @param generatedAt          스냅샷 생성 시각 (SNAPSHOT만, 나머지는 null)
 * @param computedAt           이 결과를 만든 시각 (앱 Clock). 스냅샷 생성 시각과 다르다
 */
public record ForecastView(ForecastSource source, FallbackReason fallbackReason,
                           LocalDate requestedAsOfDate, YearMonth requestedTargetMonth,
                           YearMonth resultTargetMonth, YearMonth snapshotMonth, LocalDate dataAsOfDate,
                           LocalDate basisStart, LocalDate basisEnd, int basisMonths, int observedDays,
                           BigDecimal coverageRatio, long predictedMonthlyExpense, long longTermMonthlyExpense,
                           boolean fixedBreakdownAvailable, Long fixedMonthlyTotal, List<FixedItem> fixedSchedule,
                           BigDecimal dailyAverage, DailyAverageScope dailyAverageScope, long anomalyTotal,
                           boolean lowConfidence, boolean degraded, DataVersions dataVersions,
                           DataVersions currentVersions, boolean versionsMatchCurrent, boolean targetMonthMatches,
                           boolean asOfDateMatches, boolean analysisPending, AnalysisIntegrity analysisIntegrity,
                           boolean forecastRefreshFailed, String analyticsVersion, Instant generatedAt,
                           Instant computedAt) {

    /** 분석 정합성 (5-8 N3) */
    public enum AnalysisIntegrity {
        /** 미해결 CLASSIFY·ANOMALY 실패 없음 (과거에 복구된 DEAD는 해당하지 않는다) */
        OK,
        /** 미해결 CLASSIFY·ANOMALY 실패 있음: 정상 확정 예측으로 쓰지 않는다 */
        UNRESOLVED
    }

    /** 폴백 사유: Analytics 장애와 Core 입력 용량 제한을 구분한다 (D7) */
    public enum FallbackReason {
        /** 연결 실패·타임아웃·5xx·서킷 OPEN */
        ANALYTICS_OUTAGE,
        /** 기준 기간 입력이 단일 요청 한도(건수·바이트)를 넘어 HTTP를 보내지 않음 */
        INPUT_LIMIT
    }

    /** 일평균의 계산 범위 (D2) */
    public enum DailyAverageScope {
        /** 변동비만 (고정비는 fixedSchedule로 따로) */
        VARIABLE_ONLY,
        /** 고정비 포함 전체 적격 지출 (SIMPLE_AVERAGE) */
        TOTAL_EXPENSE
    }

    /** ledger·analysis·profile 버전. 비교는 각각 한다(사전식 비교 아님) */
    public record DataVersions(long ledger, long analysis, long profile) {

        public boolean sameAs(DataVersions o) {
            return ledger == o.ledger && analysis == o.analysis && profile == o.profile;
        }

        /** 하나라도 {@code o}보다 크면 true */
        public boolean anyAhead(DataVersions o) {
            return ledger > o.ledger || analysis > o.analysis || profile > o.profile;
        }
    }

    public record FixedItem(String name, long amount, int billingDay) {
    }

    public ForecastView {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(dailyAverageScope, "dailyAverageScope");
        Objects.requireNonNull(analysisIntegrity, "analysisIntegrity");
        fixedSchedule = List.copyOf(fixedSchedule);
        if ((source == ForecastSource.ANALYTICS) != (fallbackReason == null)) {
            throw new IllegalArgumentException("fallbackReason must be set exactly for fallback sources");
        }
        if (source != ForecastSource.ANALYTICS && !degraded) {
            throw new IllegalArgumentException("fallback results are degraded");
        }
        if (source == ForecastSource.SIMPLE_AVERAGE && (!lowConfidence || fixedBreakdownAvailable
                || dailyAverageScope != DailyAverageScope.TOTAL_EXPENSE || analyticsVersion != null
                || generatedAt != null)) {
            throw new IllegalArgumentException("SIMPLE_AVERAGE contract");
        }
        if (!fixedBreakdownAvailable && (fixedMonthlyTotal != null || !fixedSchedule.isEmpty())) {
            throw new IllegalArgumentException("no fixed breakdown means no fixed total and no schedule");
        }
        if (fixedBreakdownAvailable && fixedMonthlyTotal == null) {
            throw new IllegalArgumentException("fixedMonthlyTotal missing");
        }
        if ((snapshotMonth != null) != (source == ForecastSource.SNAPSHOT && !targetMonthMatches)) {
            throw new IllegalArgumentException("snapshotMonth is only for a previous-month snapshot");
        }
    }

    /** 요청 대상 월의 예상 지출. 결과 대상 월이 요청 월과 다르면(직전 월 스냅샷) 비어 있다 */
    public OptionalLong predictedForRequestedMonth() {
        return targetMonthMatches ? OptionalLong.of(predictedMonthlyExpense) : OptionalLong.empty();
    }
}
