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
 * <p>공개 구조(record 구성 요소·팩토리·{@link #withPayAmount})는 그대로이고, 주기별 필드 조합과 지급일 판정은 내부 유형별 규칙
 * {@link Rule}({@code sealed}: {@link Rule.Monthly}·{@link Rule.Biweekly})이 맡는다. 주기 → 규칙 선택은 {@code default} 없는
 * switch 식이라 주기를 추가하고 규칙을 만들지 않으면 컴파일 오류가 난다(SPEC §10.9 X10).
 */
public record PaySchedule(PayCycle cycle, long payAmount, Integer payday, LocalDate payAnchorDate) {

    public PaySchedule {
        Objects.requireNonNull(cycle, "cycle");
        if (payAmount < 0 || payAmount > MoneyRounding.MAX_INPUT_AMOUNT) {
            throw new IllegalArgumentException("payAmount must be within 0..999,999,999,999");
        }
        rule(cycle, payday, payAnchorDate);   // 주기별 필드 조합 검증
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
        return rule(cycle, payday, payAnchorDate).isPayday(date);
    }

    /** 주기 → 유형별 지급 규칙. 필드 조합이 주기와 맞지 않으면 기존과 같은 문구의 {@link IllegalArgumentException} */
    private static Rule rule(PayCycle cycle, Integer payday, LocalDate payAnchorDate) {
        return switch (cycle) {
            case MONTHLY -> {
                if (payday == null || payday < 1 || payday > 28 || payAnchorDate != null) {
                    throw new IllegalArgumentException("MONTHLY requires payday 1..28 and no payAnchorDate");
                }
                yield new Rule.Monthly(payday);
            }
            case BIWEEKLY -> {
                if (payAnchorDate == null || payday != null) {
                    throw new IllegalArgumentException("BIWEEKLY requires payAnchorDate and no payday");
                }
                yield new Rule.Biweekly(payAnchorDate);
            }
        };
    }

    /** 유형별 지급일 규칙 (내부 전용) */
    private sealed interface Rule permits Rule.Monthly, Rule.Biweekly {

        boolean isPayday(LocalDate date);

        /** 매월 {@code payday}일 (1~28이라 말일 보정이 필요 없다) */
        record Monthly(int payday) implements Rule {
            @Override
            public boolean isPayday(LocalDate date) {
                return date.getDayOfMonth() == payday;
            }
        }

        /** {@code anchor + 14 × n} (n은 음수 포함) */
        record Biweekly(LocalDate anchor) implements Rule {
            @Override
            public boolean isPayday(LocalDate date) {
                return Math.floorMod(ChronoUnit.DAYS.between(anchor, date), 14L) == 0;
            }
        }
    }
}
