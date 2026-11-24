package com.soloproject.backend.profile.domain;

import java.math.BigDecimal;

import com.soloproject.backend.global.money.MoneyRounding;

/** 급여 주기 (SPEC §3.D) */
public enum PayCycle {
    MONTHLY,
    BIWEEKLY;

    /**
     * 환산 월급 (계산값, 저장하지 않음): MONTHLY는 회당 급여, BIWEEKLY는 회당 급여 × 26 ÷ 12 원 단위 버림.
     */
    public long monthlyIncome(long payAmount) {
        if (this == MONTHLY) {
            return payAmount;
        }
        return BigDecimal.valueOf(payAmount)
                .multiply(BigDecimal.valueOf(26))
                .divide(BigDecimal.valueOf(12), 0, MoneyRounding.AVAILABLE_BUDGET)
                .longValueExact();
    }
}
