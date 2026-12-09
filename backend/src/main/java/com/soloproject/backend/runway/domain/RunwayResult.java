package com.soloproject.backend.runway.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * 런웨이 계산 결과 (SPEC §3.D 상태표·"상태별 반환 값"). 해당 없는 값은 {@code null}이다.
 * 잔액(원)은 정확한 내부 잔액을 {@code MoneyRounding.SIMULATED_BALANCE_DISPLAY}(0 방향 버림)로 바꾼 표시값이다.
 *
 * @param endDate         계산 종료일 = balanceAsOf가 속한 달 + 59개월의 말일 (포함)
 * @param minBalance      시작 잔액을 포함한 전체 기간의 최저 잔액(급여 전 잔액 기준) 표시값. 모든 상태에서 준다
 * @param monthlyBalances balanceAsOf가 속한 달부터 정확히 60개
 * @param runwayMonths    runwayDays ÷ 30.4375, 소수 첫째 자리까지 버림 (scale 1)
 */
public record RunwayResult(RunwayStatus status, long monthlyIncome, long longTermMonthlyExpense, long netCashflow,
                           LocalDate startDate, LocalDate endDate,
                           LocalDate shortageDate, LocalDate recoveryDate,
                           LocalDate depletionDate, YearMonth depletionMonth, boolean depletesBeyondHorizon,
                           Long runwayDays, BigDecimal runwayMonths,
                           long minBalance, List<MonthlyBalance> monthlyBalances) {

    public RunwayResult {
        monthlyBalances = List.copyOf(monthlyBalances);
    }

    public record MonthlyBalance(YearMonth month, long endBalance) {
    }
}
