package com.soloproject.backend.income.dto;

import com.soloproject.backend.forecast.dto.ForecastQualityView;
import com.soloproject.backend.runway.dto.RunwayResultView;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code POST /api/v1/me/income-simulations} 응답 (API §5.4, SPEC §3.E, 2026-12-03 P6-7d 개선 WU-C). 필드는 생략하지 않는다.
 * 금액은 원 단위 정수. 현금흐름·예산 판단은 모두 유효 환산 월 소득(E) 기준이다. 예측 품질({@code forecast})과 {@code staleBalance}는
 * 최상위에 한 번만 있고 {@code newRunway}에는 없다.
 */
@Schema(description = "소득 증가·유지·감소·중단 시뮬레이션 (API §5.4). 저장하지 않는다")
public record IncomeSimulationResponseView(
        @Schema(description = "현재 환산 월 소득 C (현재 회당 급여를 기존 규칙으로 환산)") long currentMonthlyIncome,
        @Schema(description = "요청 월 소득 N (월 환산 금액)") long requestedMonthlyIncome,
        @Schema(description = "유효 환산 월 소득 E: 회당 지급액을 기존 규칙으로 다시 환산. MONTHLY는 N과 같고 BIWEEKLY는 N보다 0~2원 작을 수 있다")
        long effectiveMonthlyIncome,
        @Schema(description = "변경 후 회당 지급액(대상 유형의 역환산, 원 단위 버림): MONTHLY = N, BIWEEKLY ⌊N × 12 ÷ 26⌋, WEEKLY ⌊N × 12 ÷ 52⌋, "
                + "DAILY ⌊N × 12 ÷ (52 × 근무 요일 수)⌋. 대상 유형·실제 지급 일정이 현재와 같고 N = 현재 환산 월 소득이면 현재 회당 지급액 그대로. "
                + "NONE·IRREGULAR는 0. 대상 유형의 지급일에 더한다")
        long simulatedPayAmount,
        @Schema(description = "E 기준: E = C → UNCHANGED, E = 0 → STOPPED, E > C → INCREASE, 그 밖 DECREASE",
                allowableValues = {"INCREASE", "UNCHANGED", "DECREASE", "STOPPED"}) String changeType,
        @Schema(description = "E − C (부호 있음)") long incomeChange,
        @Schema(description = "C − L (L = 장기 월 지출)") long currentNetCashflow,
        @Schema(description = "E − L") long newNetCashflow,
        @Schema(description = "max(0, L − C)") long existingDeficit,
        @Schema(description = "max(0, L − E)") long newMonthlyDeficit,
        @Schema(description = "적용한 목표 저축액 S (생략 = 프로필 값, null = 0)") long targetSavings,
        @Schema(description = "S = 0 → NO_TARGET(목표 없음, 재정 상태 양호를 뜻하지 않음), E − L ≥ S → ACHIEVABLE, 그 밖 NOT_ACHIEVABLE",
                allowableValues = {"NO_TARGET", "ACHIEVABLE", "NOT_ACHIEVABLE"}) String savingsStatus,
        @Schema(description = "max(0, S − max(0, E − L))") long savingsShortfall,
        @Schema(description = "E − L − S (부호 있음): 변경 후 전체 소득 기준 지출·목표 저축 반영 잉여(+)·부족(−)") long monthlySurplusAfterSavings,
        @Schema(description = "목표 충족에 필요한 지출 감소액(실제 절감 가능액이 아니다)") RequiredExpenseReductionView requiredExpenseReduction,
        @Schema(description = "기존 소득 대비 증가분에서의 추가 소비 가능 금액: max(0, (E − C) − existingDeficit − S). 유지·감소·중단이면 0")
        long extraMonthlyBudget,
        @Schema(description = "extraMonthlyBudget ÷ 대상 월(balanceAsOf의 달) 실제 일수, 버림") long extraDailyBudget,
        @Schema(description = "변경 후 소득으로 다시 계산한 런웨이 (월별 잔액 60개)") RunwayResultView newRunway,
        @Schema(description = "계산에 쓴 예측의 출처·품질 (API §5.0)") ForecastQualityView forecast,
        @Schema(description = "balanceAsOf가 오늘(KST)보다 35일 넘게 지났으면 true") boolean staleBalance,
        @Schema(description = "대상 유형이 IRREGULAR(비정기 소득)이면 요청 월 소득 N을 예상 월 소득 참고값으로 돌려준다. 그 밖의 유형은 null. "
                + "확정 소득이 아니며 effectiveMonthlyIncome(0)·런웨이·changeType에 쓰지 않는다", nullable = true)
        Long expectedMonthlyIncome) {

    @Schema(description = "필요한 지출 감소액. 목표치이며 실제로 줄일 수 있는 금액을 보장하지 않는다")
    public record RequiredExpenseReductionView(
            @Schema(description = "월 적자 해소: max(0, L − E)") long toBreakEven,
            @Schema(description = "월 적자 해소 + 목표 저축: max(0, L + S − E). L보다 크면 지출 감소만으로는 충족할 수 없다") long toMeetSavings) {
    }
}
