package com.soloproject.backend.profile.domain;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 일일 예산의 기준 소득과 산정 근거 (SPEC §10.9 R23, PX X12). 예산 기준 소득을 정하는 곳은 이 클래스뿐이다(일일 예산 알림이 쓴다).
 * <ul>
 *   <li>정기 소득 유형·NONE: {@link PayCycle#monthlyIncome(long, WorkDays)}의 확정 환산 월 소득, {@link BudgetBasis#CONFIRMED}</li>
 *   <li>IRREGULAR, 예상 월 소득 있음(0 포함): 그 값, {@link BudgetBasis#EXPECTED_INCOME}</li>
 *   <li>IRREGULAR, 예상 월 소득 없음(null): 0, {@link BudgetBasis#CONFIRMED}</li>
 * </ul>
 * 예상 월 소득은 IRREGULAR에만 있어야 한다. 다른 유형에 값이 있으면 다른 기준으로 대신 계산하지 않고 {@link IllegalArgumentException}이다.
 * 런웨이·소득 시뮬레이션의 확정 소득에는 쓰지 않는다.
 */
public record BudgetIncome(long monthlyIncome, BudgetBasis basis) {

    public static BudgetIncome of(PayCycle cycle, long payAmount, WorkDays workDays, Long expectedMonthlyIncome) {
        return switch (cycle) {   // default 없음: 유형을 추가하면 컴파일 오류
            case MONTHLY, BIWEEKLY, WEEKLY, DAILY, NONE -> {
                if (expectedMonthlyIncome != null) {
                    throw new IllegalArgumentException(cycle.name() + " requires no expectedMonthlyIncome");
                }
                yield new BudgetIncome(cycle.monthlyIncome(payAmount, workDays), BudgetBasis.CONFIRMED);
            }
            case IRREGULAR -> {
                long confirmed = cycle.monthlyIncome(payAmount, workDays);   // 조합 검증 (항상 0)
                if (expectedMonthlyIncome == null) {
                    yield new BudgetIncome(confirmed, BudgetBasis.CONFIRMED);
                }
                if (expectedMonthlyIncome < 0 || expectedMonthlyIncome > MoneyRounding.MAX_INPUT_AMOUNT) {
                    throw new IllegalArgumentException("expectedMonthlyIncome must be within 0..999,999,999,999");
                }
                yield new BudgetIncome(expectedMonthlyIncome, BudgetBasis.EXPECTED_INCOME);
            }
        };
    }
}
