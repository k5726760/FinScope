package com.soloproject.backend.runway.dto;

import java.time.LocalDate;
import java.util.List;

import com.soloproject.backend.forecast.dto.ForecastQualityView;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code GET /api/v1/me/runway}·{@code POST /api/v1/me/runway/simulations} 응답 (API §5.2·§5.3, SPEC §3.D "상태별 반환 값").
 * 필드는 생략하지 않는다. 잔액(원)은 정확한 내부 잔액을 0 방향으로 버린 표시값이다.
 * <p>PX X12: 상태·날짜·잔액은 확정 소득만으로 계산한다({@code incomeBasis} 항상 CONFIRMED). 비정기 소득의 예상 월 소득은
 * {@code expectedMonthlyIncome}·{@code expectedNetCashflow} 참고값으로만 준다(일자별 계산에 넣지 않음).
 */
@Schema(description = "런웨이 계산 결과 (API §5.2)")
public record RunwayResponseView(
        @Schema(description = "SUSTAINABLE | CASH_SHORTAGE | DEPLETING",
                allowableValues = {"SUSTAINABLE", "CASH_SHORTAGE", "DEPLETING"}) String status,
        @Schema(description = "환산 월급") long monthlyIncome,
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
        @Schema(description = "balanceAsOf가 속한 달부터 정확히 60개") List<MonthlyBalanceView> monthlyBalances,
        @Schema(description = "계산에 쓴 예측의 출처·품질 (API §5.0)") ForecastQualityView forecast,
        @Schema(description = "balanceAsOf가 오늘(KST)보다 35일 넘게 지났으면 true") boolean staleBalance,
        @Schema(description = "런웨이 계산 소득 근거. 항상 CONFIRMED(확정 소득만, 예상 소득은 미래 입금으로 넣지 않음)",
                allowableValues = {"CONFIRMED"}) String incomeBasis,
        @Schema(description = "비정기 소득(IRREGULAR)의 예상 월 소득(원). 입력하지 않았거나 그 밖의 주기면 null. 확정 소득이 아니다",
                nullable = true) Long expectedMonthlyIncome,
        @Schema(description = "expectedMonthlyIncome − longTermMonthlyExpense (참고값, 부호 있음). expectedMonthlyIncome이 null이면 null. "
                + "상태 판정·일자별 계산에 쓰지 않으며 양수여도 상태를 바꾸지 않는다", nullable = true) Long expectedNetCashflow) {

    public RunwayResponseView {
        monthlyBalances = List.copyOf(monthlyBalances);
    }

    @Schema(description = "월말 잔액(표시값)")
    public record MonthlyBalanceView(@Schema(example = "2019-10") String month, long endBalance) {
    }
}
