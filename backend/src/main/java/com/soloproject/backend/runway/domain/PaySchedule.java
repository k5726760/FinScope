package com.soloproject.backend.runway.domain;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.profile.domain.PayCycle;

/**
 * 급여 지급 규칙 (SPEC §3.D). 주기·필드 조합은 프로필과 같다: {@code MONTHLY}는 {@code payday}(1~28) 필수·anchor 없음,
 * {@code BIWEEKLY}는 {@code payAnchorDate} 필수·payday 없음. 회당 급여는 0 ~ 999,999,999,999.
 * <p>{@code BIWEEKLY} 지급일은 {@code payAnchorDate + 14 × n}(n은 음수 포함 정수)이다(P6-0 N8). anchor는 주기의 기준점이며
 * 지급 시작일이 아니다. 음수 날짜 차이에서도 맞도록 {@link Math#floorMod}로 판정한다.
 */
public record PaySchedule(PayCycle cycle, long payAmount, Integer payday, LocalDate payAnchorDate) {

    public PaySchedule {
        Objects.requireNonNull(cycle, "cycle");
        if (payAmount < 0 || payAmount > MoneyRounding.MAX_INPUT_AMOUNT) {
            throw new IllegalArgumentException("payAmount must be within 0..999,999,999,999");
        }
        if (cycle == PayCycle.MONTHLY) {
            if (payday == null || payday < 1 || payday > 28 || payAnchorDate != null) {
                throw new IllegalArgumentException("MONTHLY requires payday 1..28 and no payAnchorDate");
            }
        } else if (payAnchorDate == null || payday != null) {
            throw new IllegalArgumentException("BIWEEKLY requires payAnchorDate and no payday");
        }
    }

    public static PaySchedule monthly(long payAmount, int payday) {
        return new PaySchedule(PayCycle.MONTHLY, payAmount, payday, null);
    }

    public static PaySchedule biweekly(long payAmount, LocalDate payAnchorDate) {
        return new PaySchedule(PayCycle.BIWEEKLY, payAmount, null, payAnchorDate);
    }

    /** 같은 주기·지급일에 회당 급여만 바꾼 규칙 (급여 시뮬레이션) */
    public PaySchedule withPayAmount(long newPayAmount) {
        return new PaySchedule(cycle, newPayAmount, payday, payAnchorDate);
    }

    /** 환산 월급: 기존 {@link PayCycle#monthlyIncome} 규칙 그대로 */
    public long monthlyIncome() {
        return cycle.monthlyIncome(payAmount);
    }

    public boolean isPayday(LocalDate date) {
        if (cycle == PayCycle.MONTHLY) {
            return date.getDayOfMonth() == payday;   // payday ≤ 28이라 말일 보정이 필요 없다
        }
        return Math.floorMod(ChronoUnit.DAYS.between(payAnchorDate, date), 14L) == 0;
    }
}
