package com.soloproject.backend.runway.domain;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * 급여 지급 규칙 (SPEC §3.D·§10.9). 주기·필드 조합은 프로필과 같다:
 * <ul>
 *   <li>{@code MONTHLY}: {@code payday}(1~28) 필수, anchor·근무 요일 없음</li>
 *   <li>{@code BIWEEKLY}·{@code WEEKLY}: {@code payAnchorDate} 필수, payday·근무 요일 없음</li>
 *   <li>{@code DAILY}: 근무 요일 필수, payday·anchor 없음</li>
 *   <li>{@code NONE}: 지급 일정 필드 모두 없음, 회당 금액 0</li>
 *   <li>{@code IRREGULAR}(X12): 지급 일정 필드 모두 없음, 회당 금액 0. 예상 월 소득은 지급 일정이 아니라서 여기에 없다</li>
 * </ul>
 * 회당 금액은 0 ~ 999,999,999,999.
 * <p>지급일: {@code BIWEEKLY}는 {@code anchor + 14 × n}, {@code WEEKLY}는 {@code anchor + 7 × n}(n은 음수 포함 정수, P6-0 N8·X11).
 * anchor는 주기의 기준점이며 지급 시작일이 아니다. 음수 날짜 차이에서도 맞도록 {@link Math#floorMod}로 판정한다. {@code DAILY}는
 * 근무 요일마다 그날 지급한다(공휴일 자동 제외 없음). {@code NONE}·{@code IRREGULAR}은 지급일이 없다(예상 소득으로 미래 입금을 만들지 않는다).
 * <p>공개 구조(기존 4개 인자 생성자·팩토리·{@link #withPayAmount})는 그대로이고, 주기별 필드 조합과 지급일 판정은 내부 유형별 규칙
 * {@link Rule}({@code sealed})이 맡는다. 주기 → 규칙 선택은 {@code default} 없는 switch 식이라 주기를 추가하고 규칙을 만들지 않으면
 * 컴파일 오류가 난다(SPEC §10.9 X10).
 */
public record PaySchedule(PayCycle cycle, long payAmount, Integer payday, LocalDate payAnchorDate, WorkDays workDays) {

    public PaySchedule {
        Objects.requireNonNull(cycle, "cycle");
        if (payAmount < 0 || payAmount > MoneyRounding.MAX_INPUT_AMOUNT) {
            throw new IllegalArgumentException("payAmount must be within 0..999,999,999,999");
        }
        rule(cycle, payAmount, payday, payAnchorDate, workDays);   // 주기별 필드 조합 검증
    }

    /** 근무 요일이 없는 주기용 (X10까지의 생성자, 호환 유지) */
    public PaySchedule(PayCycle cycle, long payAmount, Integer payday, LocalDate payAnchorDate) {
        this(cycle, payAmount, payday, payAnchorDate, null);
    }

    public static PaySchedule monthly(long payAmount, int payday) {
        return new PaySchedule(PayCycle.MONTHLY, payAmount, payday, null);
    }

    public static PaySchedule biweekly(long payAmount, LocalDate payAnchorDate) {
        return new PaySchedule(PayCycle.BIWEEKLY, payAmount, null, payAnchorDate);
    }

    public static PaySchedule weekly(long payAmount, LocalDate payAnchorDate) {
        return new PaySchedule(PayCycle.WEEKLY, payAmount, null, payAnchorDate);
    }

    public static PaySchedule daily(long payAmount, WorkDays workDays) {
        return new PaySchedule(PayCycle.DAILY, payAmount, null, null, workDays);
    }

    public static PaySchedule none() {
        return new PaySchedule(PayCycle.NONE, 0, null, null);
    }

    public static PaySchedule irregular() {
        return new PaySchedule(PayCycle.IRREGULAR, 0, null, null);
    }

    /**
     * 실제 지급 일정이 같은지 (X12 V2, 소득 시뮬레이션의 "N = C이면 회당 금액 유지" 판단 전용). 주기가 다르면 지급일이 일부 겹쳐도
     * 같지 않다. MONTHLY는 payday, BIWEEKLY·WEEKLY는 두 anchor의 날짜 차이가 주기(14·7일)의 배수(음수 차이 포함), DAILY는 근무 요일
     * 집합, NONE·IRREGULAR는 지급 일정이 없어 같다. 회당 금액은 비교하지 않는다. 프로필 PUT의 같은 값 판단과는 별개다.
     */
    public boolean hasSameSchedule(PaySchedule other) {
        if (other.cycle != cycle) {
            return false;
        }
        return switch (cycle) {
            case MONTHLY -> payday.equals(other.payday);
            case BIWEEKLY -> Math.floorMod(ChronoUnit.DAYS.between(payAnchorDate, other.payAnchorDate), 14L) == 0;
            case WEEKLY -> Math.floorMod(ChronoUnit.DAYS.between(payAnchorDate, other.payAnchorDate), 7L) == 0;
            case DAILY -> workDays.equals(other.workDays);
            case NONE, IRREGULAR -> true;
        };
    }

    /** 같은 주기·지급 일정(근무 요일 포함)에 회당 금액만 바꾼 규칙 (소득 시뮬레이션). NONE에 0이 아닌 금액이면 예외 */
    public PaySchedule withPayAmount(long newPayAmount) {
        return new PaySchedule(cycle, newPayAmount, payday, payAnchorDate, workDays);
    }

    /** 환산 월 소득: {@link PayCycle#monthlyIncome(long, WorkDays)} 규칙 그대로 */
    public long monthlyIncome() {
        return cycle.monthlyIncome(payAmount, workDays);
    }

    public boolean isPayday(LocalDate date) {
        return rule(cycle, payAmount, payday, payAnchorDate, workDays).isPayday(date);
    }

    /** 주기 → 유형별 지급 규칙. 필드 조합이 주기와 맞지 않으면 {@link IllegalArgumentException} (기존 두 주기의 문구는 그대로) */
    private static Rule rule(PayCycle cycle, long payAmount, Integer payday, LocalDate payAnchorDate, WorkDays workDays) {
        return switch (cycle) {
            case MONTHLY -> {
                if (payday == null || payday < 1 || payday > 28 || payAnchorDate != null) {
                    throw new IllegalArgumentException("MONTHLY requires payday 1..28 and no payAnchorDate");
                }
                requireNoWorkDays(cycle, workDays);
                yield new Rule.Monthly(payday);
            }
            case BIWEEKLY -> {
                if (payAnchorDate == null || payday != null) {
                    throw new IllegalArgumentException("BIWEEKLY requires payAnchorDate and no payday");
                }
                requireNoWorkDays(cycle, workDays);
                yield new Rule.EveryNDays(payAnchorDate, 14L);
            }
            case WEEKLY -> {
                if (payAnchorDate == null || payday != null || workDays != null) {
                    throw new IllegalArgumentException("WEEKLY requires payAnchorDate and no payday or workDays");
                }
                yield new Rule.EveryNDays(payAnchorDate, 7L);
            }
            case DAILY -> {
                if (workDays == null || payday != null || payAnchorDate != null) {
                    throw new IllegalArgumentException("DAILY requires workDays and no payday or payAnchorDate");
                }
                yield new Rule.Daily(workDays);
            }
            case NONE -> {
                if (payAmount != 0 || payday != null || payAnchorDate != null || workDays != null) {
                    throw new IllegalArgumentException("NONE requires payAmount 0 and no payday, payAnchorDate or workDays");
                }
                yield Rule.None.INSTANCE;
            }
            case IRREGULAR -> {
                if (payAmount != 0 || payday != null || payAnchorDate != null || workDays != null) {
                    throw new IllegalArgumentException(
                            "IRREGULAR requires payAmount 0 and no payday, payAnchorDate or workDays");
                }
                yield Rule.Irregular.INSTANCE;
            }
        };
    }

    private static void requireNoWorkDays(PayCycle cycle, WorkDays workDays) {
        if (workDays != null) {
            throw new IllegalArgumentException(cycle.name() + " requires no workDays");
        }
    }

    /** 유형별 지급일 규칙 (내부 전용) */
    private sealed interface Rule permits Rule.Monthly, Rule.EveryNDays, Rule.Daily, Rule.None, Rule.Irregular {

        boolean isPayday(LocalDate date);

        /** 매월 {@code payday}일 (1~28이라 말일 보정이 필요 없다) */
        record Monthly(int payday) implements Rule {
            @Override
            public boolean isPayday(LocalDate date) {
                return date.getDayOfMonth() == payday;
            }
        }

        /** {@code anchor + interval × n} (n은 음수 포함): BIWEEKLY 14일, WEEKLY 7일 */
        record EveryNDays(LocalDate anchor, long interval) implements Rule {
            @Override
            public boolean isPayday(LocalDate date) {
                return Math.floorMod(ChronoUnit.DAYS.between(anchor, date), interval) == 0;
            }
        }

        /** 근무 요일마다 그날 지급 (공휴일 자동 제외 없음) */
        record Daily(WorkDays workDays) implements Rule {
            @Override
            public boolean isPayday(LocalDate date) {
                return workDays.contains(date.getDayOfWeek());
            }
        }

        /** 지급일 없음 */
        enum None implements Rule {
            INSTANCE;

            @Override
            public boolean isPayday(LocalDate date) {
                return false;
            }
        }

        /** 비정기 소득: 확정 지급일 없음 (예상 월 소득을 미래 입금으로 만들지 않는다, SPEC §10.9 R23) */
        enum Irregular implements Rule {
            INSTANCE;

            @Override
            public boolean isPayday(LocalDate date) {
                return false;
            }
        }
    }
}
