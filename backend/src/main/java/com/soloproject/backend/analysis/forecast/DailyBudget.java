package com.soloproject.backend.analysis.forecast;

import java.math.BigInteger;
import java.time.YearMonth;

import com.soloproject.backend.profile.domain.PayCycle;

/**
 * 일일 변동비 예산 (SPEC §3.F, P5 5-6 F9). 순수 Java 계산이며 P6(가용 예산·런웨이)도 이 계약을 그대로 쓴다.
 * <pre>
 * daily_variable_budget = max(0, 환산 월급 − fixed_monthly_total − target_savings) ÷ 대상 월 실제 일수, 원 단위 버림
 * </pre>
 * 환산 월급은 {@link PayCycle#monthlyIncome}(MONTHLY = 회당 급여, BIWEEKLY = 회당 급여 × 26 ÷ 12 버림)이다.
 * 모든 중간 계산은 {@link BigInteger}(넘치지 않음)이고 결과는 0 이상 회당 급여 이하라 {@code long}에 들어간다.
 */
public final class DailyBudget {

    private DailyBudget() {
    }

    /**
     * @param fixedMonthlyTotal 예측의 고정비 합 (0 이상)
     * @param targetMonth       예측 대상 월 (as_of_date가 속한 달)
     * @return 0 이상의 일일 예산. 0이면 이미 적자라 예산 초과 알림을 만들지 않는다
     */
    public static long daily(PayCycle cycle, long payAmount, BigInteger fixedMonthlyTotal, long targetSavings,
                             YearMonth targetMonth) {
        if (payAmount < 0 || targetSavings < 0 || fixedMonthlyTotal.signum() < 0) {
            throw new IllegalArgumentException("amounts must not be negative");
        }
        BigInteger available = BigInteger.valueOf(cycle.monthlyIncome(payAmount))
                .subtract(fixedMonthlyTotal).subtract(BigInteger.valueOf(targetSavings));
        if (available.signum() <= 0) {
            return 0;
        }
        return available.divide(BigInteger.valueOf(targetMonth.lengthOfMonth())).longValueExact();   // 양수 나눗셈 = 버림
    }
}
