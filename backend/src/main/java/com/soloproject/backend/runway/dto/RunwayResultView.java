package com.soloproject.backend.runway.dto;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 런웨이 계산 결과만 담은 모양 (소득 시뮬레이션의 {@code newRunway}, API §5.4, 2026-12-03 P6-7d 개선 WU-C 7-E).
 * 필드 이름·의미는 {@link RunwayResponseView}의 계산 필드와 같다. 예측 품질 객체({@code forecast})와 {@code staleBalance}는
 * 상위 응답의 최상위에 한 번만 두므로 여기에는 없다.
 */
@Schema(description = "변경 후 소득으로 다시 계산한 런웨이 (GET /runway 응답의 계산 필드와 같음, forecast·staleBalance 제외)")
public record RunwayResultView(
        @Schema(description = "SUSTAINABLE | CASH_SHORTAGE | DEPLETING",
                allowableValues = {"SUSTAINABLE", "CASH_SHORTAGE", "DEPLETING"}) String status,
        @Schema(description = "환산 월 소득 (소득 시뮬레이션에서는 유효 환산 월 소득 E)") long monthlyIncome,
        @Schema(description = "예측의 장기 월 지출(평균 월 30.4375일)") long longTermMonthlyExpense,
        @Schema(description = "monthlyIncome − longTermMonthlyExpense. 상태 판정 입력") long netCashflow,
        @Schema(description = "계산 시작일 = balanceAsOf 다음 날") LocalDate startDate,
        @Schema(description = "기간 안 최초 0 이하일. DEPLETING(기간 안 소진)만", nullable = true) LocalDate depletionDate,
        @Schema(description = "소진 월 (YYYY-MM). DEPLETING(기간 안 소진)만", nullable = true, example = "2020-01") String depletionMonth,
        @Schema(description = "장기 적자지만 60개 달력 월 안에 소진하지 않음") boolean depletesBeyondHorizon,
        @Schema(description = "최초 0 이하일. CASH_SHORTAGE만", nullable = true) LocalDate shortageDate,
        @Schema(description = "시작 잔액을 포함한 전체 기간 최저 잔액(표시값). 모든 상태") long minBalance,
        @Schema(description = "최초 부족 뒤 처음 0 초과가 된 날. CASH_SHORTAGE이고 기간 안에 회복했을 때만", nullable = true)
        LocalDate recoveryDate,
        @Schema(description = "소진일 − balanceAsOf. DEPLETING(기간 안 소진)만", nullable = true) Long runwayDays,
        @Schema(description = "runwayDays ÷ 30.4375 소수 첫째 자리 버림(문자열). DEPLETING(기간 안 소진)만", nullable = true,
                example = "3.7") String runwayMonths,
        @Schema(description = "balanceAsOf가 속한 달부터 정확히 60개") List<RunwayResponseView.MonthlyBalanceView> monthlyBalances) {

    public RunwayResultView {
        monthlyBalances = List.copyOf(monthlyBalances);
    }
}
