package com.soloproject.backend.analysis.forecast;

import java.math.BigInteger;
import java.time.YearMonth;

import com.soloproject.backend.profile.domain.BudgetIncome;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * 일일 변동비 예산 (SPEC §3.F, P5 5-6 F9). 순수 Java 계산이며 P6(가용 예산·런웨이)도 이 계약을 그대로 쓴다.
 * <pre>
 * daily_variable_budget = max(0, 환산 월급 − fixed_monthly_total − target_savings) ÷ 대상 월 실제 일수, 원 단위 버림
 * </pre>
 * 환산 월급은 {@link PayCycle#monthlyIncome(long, WorkDays)}(SPEC §10.9 표)이며 이 클래스는 같은 공식을 다시 만들지 않는다.
 * 월 일수 나눗셈만 이 클래스가 맡는다. {@code NONE}은 환산 월 소득이 0이라 예산이 0이고, 예산 초과 알림이 생기지 않는다(X11).
 * X12: IRREGULAR는 예상 월 소득이 있으면 그 값을 기준 소득으로 쓴다({@link BudgetIncome}이 정하고 이 클래스는 나눗셈만 한다).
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
        return daily(cycle, payAmount, null, fixedMonthlyTotal, targetSavings, targetMonth);
    }

    /**
     * 근무 요일을 함께 받는 형태 (PX X11). {@code DAILY}는 근무 요일이 있어야 하고, 그 밖의 주기는 {@code null}이어야 한다
     * (맞지 않으면 {@link IllegalArgumentException}).
     */
    public static long daily(PayCycle cycle, long payAmount, WorkDays workDays, BigInteger fixedMonthlyTotal,
                             long targetSavings, YearMonth targetMonth) {
        if (payAmount < 0) {
            throw new IllegalArgumentException("amounts must not be negative");
        }
        return daily(cycle.monthlyIncome(payAmount, workDays), fixedMonthlyTotal, targetSavings, targetMonth);
    }

    /** 예산 기준 소득({@link BudgetIncome#monthlyIncome()}, PX X12)으로 계산한다. 공식은 위와 같다 */
    public static long daily(BudgetIncome income, BigInteger fixedMonthlyTotal, long targetSavings, YearMonth targetMonth) {
        return daily(income.monthlyIncome(), fixedMonthlyTotal, targetSavings, targetMonth);
    }

    private static long daily(long monthlyIncome, BigInteger fixedMonthlyTotal, long targetSavings, YearMonth targetMonth) {
        if (monthlyIncome < 0 || targetSavings < 0 || fixedMonthlyTotal.signum() < 0) {
            throw new IllegalArgumentException("amounts must not be negative");
        }
        BigInteger available = BigInteger.valueOf(monthlyIncome)
                .subtract(fixedMonthlyTotal).subtract(BigInteger.valueOf(targetSavings));
        if (available.signum() <= 0) {
            return 0;
        }
        return available.divide(BigInteger.valueOf(targetMonth.lengthOfMonth())).longValueExact();   // 양수 나눗셈 = 버림
    }
}
