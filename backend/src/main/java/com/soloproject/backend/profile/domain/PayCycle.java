package com.soloproject.backend.profile.domain;

import java.math.BigDecimal;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 급여 주기 (SPEC §3.D). 주기마다 다른 계산은 {@code default} 없는 switch 식으로 모든 값을 빠짐없이 다룬다(SPEC §10.9 X10):
 * 값을 추가하고 한 곳이라도 처리하지 않으면 컴파일 오류가 난다.
 */
public enum PayCycle {
    MONTHLY,
    BIWEEKLY;

    /**
     * 환산 월급 (계산값, 저장하지 않음): MONTHLY는 회당 급여, BIWEEKLY는 회당 급여 × 26 ÷ 12 원 단위 버림.
     */
    public long monthlyIncome(long payAmount) {
        return switch (this) {
            case MONTHLY -> payAmount;
            case BIWEEKLY -> BigDecimal.valueOf(payAmount)
                    .multiply(BigDecimal.valueOf(26))
                    .divide(BigDecimal.valueOf(12), 0, MoneyRounding.AVAILABLE_BUDGET)
                    .longValueExact();
        };
    }

    /**
     * DB {@code financial_profiles.pay_cycle} 값 → 급여 주기 (SPEC §10.9 X10). DB 값을 읽는 곳은 모두 이 함수를 쓴다.
     * 코드가 모르는 값은 다른 주기로 대신 계산하지 않고 계약 위반으로 실패한다. 예외 종류는 기존 {@code valueOf}와 같은
     * {@link IllegalArgumentException}이라 기존 처리가 그대로다(API {@code 500 INTERNAL_ERROR}, Outbox
     * {@code UNEXPECTED_ERROR}). 문구에는 저장된 값을 넣지 않는다. NULL은 기존처럼 {@link NullPointerException}이다
     * (컬럼이 NOT NULL·CHECK 제약이라 정상 데이터에서는 일어나지 않는다).
     */
    public static PayCycle fromDatabase(String stored) {
        Objects.requireNonNull(stored, "pay_cycle");
        for (PayCycle cycle : values()) {
            if (cycle.name().equals(stored)) {
                return cycle;
            }
        }
        throw new IllegalArgumentException("pay_cycle contract violation: unsupported stored value");
    }
}
