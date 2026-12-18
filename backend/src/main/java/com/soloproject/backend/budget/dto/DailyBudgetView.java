package com.soloproject.backend.budget.dto;

import java.time.LocalDate;
import java.util.List;

import com.soloproject.backend.forecast.dto.ForecastQualityView;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 일일 예산 (API §5.8, SPEC §3.F·§3.G). 예산 기준일({@code analysisDate} = 프로필 잔액 기준일)과 서버 오늘({@code today})은 다르다:
 * 같을 때만 "오늘의 예산"으로 표시한다. 날짜 범위는 예산 초과 알림과 같은 [analysisDate − 6일, analysisDate] 7일이다.
 */
@Schema(name = "DailyBudget")
public record DailyBudgetView(
        @Schema(description = "예산 기준일 (프로필 잔액 기준일 = 분석 기준일)") LocalDate analysisDate,
        @Schema(description = "서버 KST 오늘") LocalDate today,
        @Schema(description = "예산 대상 월 (analysisDate가 속한 달)", example = "2026-12") String targetMonth,
        @Schema(description = "일일 변동비 예산(원, SPEC §3.F). 고정비 내역이 없는 단순 평균 폴백이거나 직전 월 스냅샷이면 null",
                nullable = true) Long dailyBudget,
        @Schema(description = "CONFIRMED | EXPECTED_INCOME (예산 기준 소득)") String budgetBasis,
        @Schema(description = "날짜 오름차순 7일") List<Day> days,
        @Schema(description = "잔액 기준일이 35일 넘게 지났는가") boolean staleBalance,
        @Schema(description = "계산에 쓴 예측의 품질 (API §5.0)") ForecastQualityView forecast) {

    /**
     * @param remaining dailyBudget − variableSpent (음수 = 초과액). dailyBudget이 null이면 null
     * @param exceeded  예산 초과 알림 조건과 같음: dailyBudget &gt; 0 이고 variableSpent &gt; dailyBudget. dailyBudget이 null이면 null
     */
    @Schema(name = "DailyBudgetDay")
    public record Day(LocalDate date, long variableSpent, @Schema(nullable = true) Long remaining,
                      @Schema(nullable = true) Boolean exceeded) {
    }
}
