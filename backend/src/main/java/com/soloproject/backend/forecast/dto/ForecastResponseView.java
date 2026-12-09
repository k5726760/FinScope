package com.soloproject.backend.forecast.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code GET /api/v1/me/forecast} 응답 (API §5.1, 2026-12-01 P6-0 결정 ②·③). 내부 {@code ForecastView}와 다른 공개 DTO다.
 * 필드는 생략하지 않는다: null = 계산할 수 없거나 해당 없음, 0 = 실제 계산 결과 0. 금액은 정수, 일평균·수집 비율은 10진수 문자열.
 * 내부 데이터 버전·버전 일치 여부·분석 엔진 버전·기준 개월 수는 공개하지 않는다.
 */
@Schema(description = "월 지출 예측 (API §5.1)")
public record ForecastResponseView(
        @Schema(description = "요청 기준일(프로필 balanceAsOf)") LocalDate asOfDate,
        @Schema(description = "요청 대상 월", example = "2019-10") String targetMonth,
        @Schema(description = "결과가 실제로 예측한 대상 월", example = "2019-10") String resultTargetMonth,
        @Schema(description = "직전 달 스냅샷의 대상 월, 같은 달이면 null", nullable = true) String snapshotMonth,
        @Schema(description = "결과를 만든 기준일") LocalDate dataAsOfDate,
        @Schema(description = "결과 기준 기간 시작") LocalDate basisStart,
        @Schema(description = "결과 기준 기간 끝") LocalDate basisEnd,
        @Schema(description = "기준 기간 관측 일수") int observedDays,
        @Schema(description = "수집 비율(소수 2자리 문자열)", example = "1.00") String coverageRatio,
        @Schema(description = "요청 대상 월의 예상 지출. 직전 달 스냅샷이면 null", nullable = true) Long predictedMonthlyExpense,
        @Schema(description = "결과 대상 월의 예상 지출(직전 달이면 참고값)") long resultPredictedMonthlyExpense,
        @Schema(description = "평균 월(30.4375일) 기준 장기 예상 지출") long longTermMonthlyExpense,
        @Schema(description = "고정비를 따로 구분할 수 있는지") boolean fixedBreakdownAvailable,
        @Schema(description = "고정비 월 합계. fixedBreakdownAvailable=false면 null", nullable = true) Long fixedMonthlyTotal,
        @Schema(description = "고정비 일정. fixedBreakdownAvailable=true면 []은 고정비 없음, false면 []은 구분 불가")
        List<FixedScheduleItem> fixedSchedule,
        @Schema(description = "일평균 범위", allowableValues = {"VARIABLE_ONLY", "TOTAL_EXPENSE"}) String dailyAverageScope,
        @Schema(description = "변동비 일평균. VARIABLE_ONLY가 아니면 null", nullable = true, example = "28044.30")
        String variableDailyAverage,
        @Schema(description = "고정비 포함 전체 지출 일평균. TOTAL_EXPENSE가 아니면 null", nullable = true) String totalDailyAverage,
        @Schema(description = "기준 기간 이상 지출 합계(예측에서 제외)") long anomalyTotal,
        @Schema(description = "데이터 품질이 낮음") boolean lowConfidence,
        @Schema(description = "ANALYTICS | SNAPSHOT | SIMPLE_AVERAGE", allowableValues = {"ANALYTICS", "SNAPSHOT", "SIMPLE_AVERAGE"})
        String source,
        @Schema(description = "폴백 이유. ANALYTICS면 null", allowableValues = {"ANALYTICS_OUTAGE", "INPUT_LIMIT"}, nullable = true)
        String fallbackReason,
        @Schema(description = "실시간 분석 결과가 아님(폴백)") boolean degraded,
        @Schema(description = "OK | UNRESOLVED", allowableValues = {"OK", "UNRESOLVED"}) String analysisIntegrity,
        @Schema(description = "저장된 예측 갱신 실패 상태(실시간 분석 성공과 별개)") boolean forecastRefreshFailed,
        @Schema(description = "스냅샷 생성 시각. SNAPSHOT이 아니면 null", nullable = true) OffsetDateTime generatedAt,
        @Schema(description = "이번 조회에서 결과를 만든 시각") OffsetDateTime computedAt,
        @Schema(description = "balanceAsOf가 오늘(KST)보다 35일 넘게 지났으면 true") boolean staleBalance) {

    public ForecastResponseView {
        fixedSchedule = List.copyOf(fixedSchedule);
    }

    @Schema(description = "고정비 항목")
    public record FixedScheduleItem(String name, long amount, int billingDay) {
    }
}
