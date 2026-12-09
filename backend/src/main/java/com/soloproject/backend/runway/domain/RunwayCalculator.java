package com.soloproject.backend.runway.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 자산 런웨이 일자별 시뮬레이션 (SPEC §3.D, P6-0 N5~N8·결정 ⑤). 순수 Java: Spring·DB·HTTP·시스템 시계에 의존하지 않는다.
 *
 * <p><b>기간</b>: {@code balanceAsOf + 1}일부터 ({@code balanceAsOf}가 속한 달 + 59개월)의 말일까지(포함). 월별 잔액은 정확히 60개.
 *
 * <p><b>하루 처리 순서</b>
 * <ol>
 *   <li>일평균 차감 (VARIABLE_ONLY는 변동비, TOTAL_EXPENSE는 전체 지출)</li>
 *   <li>그날 결제일인 고정비 차감 (VARIABLE_ONLY만, 결제일이 말일보다 크면 말일)</li>
 *   <li>급여 전 판정: 잔액 ≤ 0이면 부족·소진(처음 그런 날 = first_non_positive_date), 최저 잔액 비교</li>
 *   <li>급여 가산</li>
 *   <li>하루 종료 판정: 첫 부족 이후(같은 날 포함) 잔액 > 0이 처음인 날 = 회복일, 말일이면 월 종료 잔액</li>
 * </ol>
 *
 * <p><b>금액</b>: 내부 잔액은 반올림 없이 {@link BigDecimal}로 누적한다(정수 + 소수 2자리 일평균이라 항상 정확).
 * 판정·최저 잔액·범위 검사는 내부 값으로 하고, 원 단위 표시만 {@link MoneyRounding#SIMULATED_BALANCE_DISPLAY}.
 * 금액을 하나 반영할 때마다(일평균, 고정비 항목별, 급여) 정확한 잔액이 ±(2^53 − 1) 안인지 확인하고, 벗어나면 그 자리에서
 * {@link SimulationException.Reason#AMOUNT_OUT_OF_RANGE}로 멈춘다.
 *
 * <p><b>상태</b>: {@code net_cashflow = 환산 월급 − longTermMonthlyExpense}로 정하고 날짜는 일자별 결과로 정한다(SPEC §3.D 상태표).
 */
public final class RunwayCalculator {

    /** 개월 환산 분모 30.4375일을 정수로: runwayMonths(소수 1자리) = ⌊days × 100,000 ÷ 304,375⌋ ÷ 10 */
    private static final long DAYS_PER_MONTH_X10000 = 304_375L;
    private static final int HORIZON_MONTHS = 60;

    private RunwayCalculator() {
    }

    public static RunwayResult calculate(RunwayInput input) {
        LocalDate asOf = input.balanceAsOf();
        LocalDate start = asOf.plusDays(1);
        YearMonth firstMonth = YearMonth.from(asOf);
        LocalDate end = firstMonth.plusMonths(HORIZON_MONTHS - 1L).atEndOfMonth();

        long monthlyIncome = input.pay().monthlyIncome();
        long net = SafeAmount.check(Math.subtractExact(monthlyIncome, input.longTermMonthlyExpense()), "netCashflow");

        DailyDeduction deduction = input.deduction();
        BigDecimal dailyAverage = deduction.dailyAverage();
        List<DailyDeduction.FixedCharge> fixed = deduction instanceof DailyDeduction.VariableOnly v
                ? v.fixedSchedule() : List.of();
        BigDecimal pay = BigDecimal.valueOf(input.pay().payAmount());

        BigDecimal balance = BigDecimal.valueOf(input.currentBalance());
        BigDecimal min = balance;   // 시작 잔액도 최저 잔액 비교에 포함
        List<RunwayResult.MonthlyBalance> months = new ArrayList<>(HORIZON_MONTHS);
        if (asOf.equals(firstMonth.atEndOfMonth())) {
            months.add(new RunwayResult.MonthlyBalance(firstMonth, display(balance)));   // 첫 달에 계산할 날이 없음
        }

        LocalDate firstNonPositive = null;
        LocalDate recovery = null;
        for (LocalDate day = start; !day.isAfter(end); day = day.plusDays(1)) {
            // 1. 일평균
            balance = SafeAmount.check(balance.subtract(dailyAverage), "simulated balance");
            // 2. 고정비 (항목마다 검사)
            int lastDay = day.lengthOfMonth();
            for (DailyDeduction.FixedCharge charge : fixed) {
                if (Math.min(charge.billingDay(), lastDay) == day.getDayOfMonth()) {
                    balance = SafeAmount.check(balance.subtract(BigDecimal.valueOf(charge.amount())), "simulated balance");
                }
            }
            // 3. 급여 전 판정
            if (balance.signum() <= 0 && firstNonPositive == null) {
                firstNonPositive = day;
            }
            if (balance.compareTo(min) < 0) {
                min = balance;
            }
            // 4. 급여
            if (input.pay().isPayday(day)) {
                balance = SafeAmount.check(balance.add(pay), "simulated balance");
            }
            // 5. 하루 종료 판정
            if (firstNonPositive != null && recovery == null && balance.signum() > 0) {
                recovery = day;
            }
            if (day.getDayOfMonth() == lastDay) {
                months.add(new RunwayResult.MonthlyBalance(YearMonth.from(day), display(balance)));
            }
        }
        if (months.size() != HORIZON_MONTHS) {
            throw new IllegalStateException("monthly balances must have exactly 60 entries: " + months.size());
        }

        RunwayStatus status;
        LocalDate shortageDate = null;
        LocalDate recoveryDate = null;
        LocalDate depletionDate = null;
        boolean beyondHorizon = false;
        if (net >= 0) {
            if (firstNonPositive == null) {
                status = RunwayStatus.SUSTAINABLE;
            } else {
                status = RunwayStatus.CASH_SHORTAGE;
                shortageDate = firstNonPositive;
                recoveryDate = recovery;
            }
        } else {
            status = RunwayStatus.DEPLETING;
            depletionDate = firstNonPositive;
            beyondHorizon = firstNonPositive == null;
        }
        Long runwayDays = null;
        BigDecimal runwayMonths = null;
        if (depletionDate != null) {
            long days = ChronoUnit.DAYS.between(asOf, depletionDate);
            runwayDays = days;
            runwayMonths = BigDecimal.valueOf(Math.multiplyExact(days, 100_000L) / DAYS_PER_MONTH_X10000, 1);
        }
        return new RunwayResult(status, monthlyIncome, input.longTermMonthlyExpense(), net, start, end,
                shortageDate, recoveryDate, depletionDate, depletionDate == null ? null : YearMonth.from(depletionDate),
                beyondHorizon, runwayDays, runwayMonths, display(min), months);
    }

    /** 정확한 내부 잔액 → 원 단위 표시값 (0 방향 버림). 범위는 반영 단계에서 이미 검사했다 */
    static long display(BigDecimal exact) {
        return exact.setScale(0, MoneyRounding.SIMULATED_BALANCE_DISPLAY).longValueExact();
    }
}
