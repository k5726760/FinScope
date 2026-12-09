package com.soloproject.backend.runway.domain;

import java.time.LocalDate;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 런웨이 계산 입력 (SPEC §3.D).
 *
 * @param currentBalance         시작 잔액 (0 ~ 999,999,999,999, 음수 거부)
 * @param balanceAsOf            잔액 기준일. 계산은 다음 날부터
 * @param pay                    급여 규칙. 환산 월급은 이 규칙에서 계산한다(급여 시뮬레이션은 역산한 회당 급여)
 * @param deduction              매일 차감 규칙 (VARIABLE_ONLY / TOTAL_EXPENSE)
 * @param longTermMonthlyExpense 예측의 장기 월 지출(평균 월 30.4375일, 올림 완료값). 다시 계산하지 않는다
 */
public record RunwayInput(long currentBalance, LocalDate balanceAsOf, PaySchedule pay, DailyDeduction deduction,
                          long longTermMonthlyExpense) {

    public RunwayInput {
        if (currentBalance < 0 || currentBalance > MoneyRounding.MAX_INPUT_AMOUNT) {
            throw new IllegalArgumentException("currentBalance must be within 0..999,999,999,999");
        }
        Objects.requireNonNull(balanceAsOf, "balanceAsOf");
        Objects.requireNonNull(pay, "pay");
        Objects.requireNonNull(deduction, "deduction");
        if (longTermMonthlyExpense < 0) {
            throw new IllegalArgumentException("longTermMonthlyExpense must not be negative");
        }
        SafeAmount.check(longTermMonthlyExpense, "longTermMonthlyExpense");
    }
}
