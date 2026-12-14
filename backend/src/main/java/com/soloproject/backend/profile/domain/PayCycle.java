package com.soloproject.backend.profile.domain;

import java.math.BigDecimal;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 급여 주기 (SPEC §3.D·§10.9). 주기마다 다른 계산은 {@code default} 없는 switch 식으로 모든 값을 빠짐없이 다룬다(SPEC §10.9 X10):
 * 값을 추가하고 한 곳이라도 처리하지 않으면 컴파일 오류가 난다.
 * <p>X11(2026-12-14): {@code WEEKLY}(매주 지급)·{@code DAILY}(근무일마다 지급)·{@code NONE}(정기 소득 없음)을 추가했다.
 * 환산 월 소득은 이 클래스만 계산한다(일일 예산·프로필 응답·런웨이·소득 시뮬레이션이 같은 계산을 쓴다).
 * <p>X12(2026-12-14): {@code IRREGULAR}(비정기 소득)를 추가했다. 확정 월 소득은 0이고 사용자가 입력한 예상 월 소득은 이 계산에
 * 들어오지 않는다(예산 기준 소득은 {@code IncomeBasis}, SPEC §10.9 R23).
 */
public enum PayCycle {
    MONTHLY,
    BIWEEKLY,
    WEEKLY,
    DAILY,
    NONE,
    IRREGULAR;

    /**
     * 환산 월 소득 (계산값, 저장하지 않음). 근무 요일이 필요 없는 주기용이며 {@link #monthlyIncome(long, WorkDays)}에 근무 요일 없이
     * 넘긴 것과 같다. {@code DAILY}는 근무 요일이 있어야 하므로 {@link IllegalArgumentException}이다.
     */
    public long monthlyIncome(long payAmount) {
        return monthlyIncome(payAmount, null);
    }

    /**
     * 환산 월 소득 (SPEC §10.9 표, 원 단위 버림):
     * <ul>
     *   <li>MONTHLY: P</li>
     *   <li>BIWEEKLY: ⌊P × 26 ÷ 12⌋</li>
     *   <li>WEEKLY: ⌊P × 52 ÷ 12⌋</li>
     *   <li>DAILY: ⌊P × k × 52 ÷ 12⌋ (k = 근무 요일 수 1~7, 실제 달의 근무일 수가 아니다)</li>
     *   <li>NONE: 0 (회당 금액은 0이어야 한다)</li>
     *   <li>IRREGULAR: 확정 0 (회당 금액은 0이어야 한다. 예상 월 소득은 확정 소득이 아니다)</li>
     * </ul>
     * 근무 요일은 {@code DAILY}에만 있어야 한다. 조합이 맞지 않으면 다른 주기로 대신 계산하지 않고 {@link IllegalArgumentException}이다.
     */
    public long monthlyIncome(long payAmount, WorkDays workDays) {
        return switch (this) {
            case MONTHLY -> {
                requireNoWorkDays(workDays);
                yield payAmount;
            }
            case BIWEEKLY -> {
                requireNoWorkDays(workDays);
                yield scaledDown(payAmount, 26);
            }
            case WEEKLY -> {
                requireNoWorkDays(workDays);
                yield scaledDown(payAmount, 52);
            }
            case DAILY -> {
                if (workDays == null) {
                    throw new IllegalArgumentException("DAILY requires workDays");
                }
                yield scaledDown(payAmount, 52L * workDays.count());
            }
            case NONE -> {
                requireNoWorkDays(workDays);
                if (payAmount != 0) {
                    throw new IllegalArgumentException("NONE requires payAmount 0");
                }
                yield 0L;
            }
            case IRREGULAR -> {
                requireNoWorkDays(workDays);
                if (payAmount != 0) {
                    throw new IllegalArgumentException("IRREGULAR requires payAmount 0");
                }
                yield 0L;
            }
        };
    }

    /** ⌊P × 연간 지급 횟수 ÷ 12⌋ (기존 BIWEEKLY와 같은 BigDecimal·버림 규칙) */
    private static long scaledDown(long payAmount, long paymentsPerYear) {
        return BigDecimal.valueOf(payAmount)
                .multiply(BigDecimal.valueOf(paymentsPerYear))
                .divide(BigDecimal.valueOf(12), 0, MoneyRounding.AVAILABLE_BUDGET)
                .longValueExact();
    }

    private void requireNoWorkDays(WorkDays workDays) {
        if (workDays != null) {
            throw new IllegalArgumentException(name() + " requires no workDays");
        }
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
