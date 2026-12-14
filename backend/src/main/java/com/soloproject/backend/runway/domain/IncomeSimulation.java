package com.soloproject.backend.runway.domain;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.profile.domain.PayCycle;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Objects;

/**
 * 소득 증가·유지·감소·중단 시뮬레이션 (SPEC §3.E, 2026-12-03 P6-7d 개선 WU-C, 결정 D8·D9 + 보완 7-A~7-E). 순수 Java.
 * 이전 급여 인상 전용 계산(SalarySimulation)을 일반화했다. 현금흐름 판단은 모두 유효 환산 월 소득 E 기준이다.
 * <pre>
 * C = 현재 환산 월 소득 (현재 회당 급여 · 기존 PayCycle 규칙)
 * N = 요청 월 소득 (월 환산 금액, 0 ~ 999,999,999,999)
 * P = 시뮬레이션 회당 지급액 (현재 주기·지급 일정 그대로, X11까지 유형 전환 없음):
 *     MONTHLY N
 *     BIWEEKLY·WEEKLY·DAILY는 N = C이면 현재 회당 지급액 그대로, 그 밖은
 *       BIWEEKLY ⌊N × 12 ÷ 26⌋, WEEKLY ⌊N × 12 ÷ 52⌋, DAILY ⌊N × 12 ÷ (52 × k)⌋ (k = 근무 요일 수)
 *     NONE은 N = 0만 (P = 0, 지급 일정 없음 그대로). N &gt; 0은 API 계층이 400으로 거부한다(PX X11 U2)
 *     (2026-12-03 WU-C 보완: 현재와 같은 월 소득 요청이 역산·버림으로 지급액을 줄이지 않게 한다)
 * E = 유효 환산 월 소득 = PayCycle.monthlyIncome(P, 근무 요일)   (BIWEEKLY·WEEKLY·DAILY는 N보다 작을 수 있다)
 * L = 장기 월 지출, S = 적용 목표 저축액
 *
 * changeType: E = C → UNCHANGED, E = 0 → STOPPED, E &gt; C → INCREASE, 그 밖 DECREASE (순서대로)
 * incomeChange = E − C
 * currentNetCashflow = C − L, newNetCashflow = E − L
 * existingDeficit = max(0, L − C), newMonthlyDeficit = max(0, L − E)
 * monthlySurplusAfterSavings = E − L − S
 * savingsShortfall = max(0, S − max(0, E − L))
 * savingsStatus: S = 0 → NO_TARGET, E − L ≥ S → ACHIEVABLE, 그 밖 NOT_ACHIEVABLE
 * extraMonthlyBudget = max(0, (E − C) − existingDeficit − S), extraDailyBudget = ⌊extra ÷ 대상 월 일수⌋
 * requiredExpenseReduction: toBreakEven = max(0, L − E), toMeetSavings = max(0, L + S − E)
 * newRunway = RunwayCalculator(현재 잔액·기준일, 기존 지급 주기·지급일에 P를 적용, 같은 일평균·고정비 일정, L)
 * </pre>
 * 목표 저축은 예산 필드에서만 쓰고 런웨이 잔액에서 빼지 않는다(SPEC §3.D). 새 소득은 기준일 다음 날부터 계산 기간 끝까지 계속 적용된다.
 * 모든 결과 금액은 안전 정수 범위를 검사한다(넘으면 {@link SimulationException.Reason#AMOUNT_OUT_OF_RANGE}).
 */
public final class IncomeSimulation {

    /** 소득 변화 유형 (E 기준, 7-A) */
    public enum ChangeType { INCREASE, UNCHANGED, DECREASE, STOPPED }

    /** 목표 저축 상태 (7-B). NO_TARGET은 재정 상태가 양호하다는 뜻이 아니다 */
    public enum SavingsStatus { NO_TARGET, ACHIEVABLE, NOT_ACHIEVABLE }

    private IncomeSimulation() {
    }

    /**
     * @param currentBalance         시작 잔액 (현재 프로필)
     * @param balanceAsOf            잔액 기준일 (대상 월 = 이 날짜의 달)
     * @param currentPay             현재 급여 규칙 (프로필)
     * @param requestedMonthlyIncome 요청 월 소득 N (0 ~ 999,999,999,999, 월 환산 금액)
     * @param targetSavings          최종 적용 목표 저축액 S (0 ~ 999,999,999,999). 생략·null 해석은 API 계층이 끝낸 값
     */
    public record Input(long currentBalance, LocalDate balanceAsOf, PaySchedule currentPay, long requestedMonthlyIncome,
                        long targetSavings, DailyDeduction deduction, long longTermMonthlyExpense) {
        public Input {
            Objects.requireNonNull(balanceAsOf, "balanceAsOf");
            Objects.requireNonNull(currentPay, "currentPay");
            Objects.requireNonNull(deduction, "deduction");
            if (requestedMonthlyIncome < 0 || requestedMonthlyIncome > MoneyRounding.MAX_INPUT_AMOUNT) {
                throw new IllegalArgumentException("requestedMonthlyIncome must be within 0..999,999,999,999");
            }
            if (targetSavings < 0 || targetSavings > MoneyRounding.MAX_INPUT_AMOUNT) {
                throw new IllegalArgumentException("targetSavings must be within 0..999,999,999,999");
            }
        }
    }

    public record Result(long currentMonthlyIncome, long requestedMonthlyIncome, long effectiveMonthlyIncome,
                         long simulatedPayAmount, ChangeType changeType, long incomeChange, long currentNetCashflow,
                         long newNetCashflow, long existingDeficit, long newMonthlyDeficit, long targetSavings,
                         SavingsStatus savingsStatus, long savingsShortfall, long monthlySurplusAfterSavings,
                         long requiredReductionToBreakEven, long requiredReductionToMeetSavings, long extraMonthlyBudget,
                         long extraDailyBudget, RunwayResult newRunway) {
    }

    public static Result calculate(Input in) {
        long c = in.currentPay().monthlyIncome();
        long n = in.requestedMonthlyIncome();
        PaySchedule current = in.currentPay();
        long simulatedPay = switch (current.cycle()) {   // default 없음: 주기를 추가하면 컴파일 오류 (X10)
            case MONTHLY -> n;
            case BIWEEKLY -> reverse(n, c, current.payAmount(), 26L);
            case WEEKLY -> reverse(n, c, current.payAmount(), 52L);
            case DAILY -> reverse(n, c, current.payAmount(), Math.multiplyExact(52L, current.workDays().count()));
            case NONE -> {
                if (n != 0) {
                    throw new IllegalArgumentException("NONE supports only requestedMonthlyIncome 0");
                }
                yield 0L;
            }
        };
        PaySchedule newPay = in.currentPay().withPayAmount(simulatedPay);
        long e = newPay.monthlyIncome();
        long l = in.longTermMonthlyExpense();
        long s = in.targetSavings();

        ChangeType changeType = e == c ? ChangeType.UNCHANGED
                : e == 0 ? ChangeType.STOPPED
                : e > c ? ChangeType.INCREASE
                : ChangeType.DECREASE;
        long incomeChange = Math.subtractExact(e, c);
        long currentNet = Math.subtractExact(c, l);
        long newNet = Math.subtractExact(e, l);
        long existingDeficit = Math.max(0, Math.negateExact(currentNet));
        long newDeficit = Math.max(0, Math.negateExact(newNet));
        long surplusAfterSavings = Math.subtractExact(newNet, s);
        long shortfall = Math.max(0, Math.subtractExact(s, Math.max(0, newNet)));
        SavingsStatus savingsStatus = s == 0 ? SavingsStatus.NO_TARGET
                : newNet >= s ? SavingsStatus.ACHIEVABLE
                : SavingsStatus.NOT_ACHIEVABLE;
        long extraMonthly = Math.max(0, Math.subtractExact(Math.subtractExact(incomeChange, existingDeficit), s));
        long days = YearMonth.from(in.balanceAsOf()).lengthOfMonth();
        long extraDaily = extraMonthly / days;   // 0 이상 정수 나눗셈 = 버림 (DailyBudget과 같은 방식)
        long toBreakEven = newDeficit;           // max(0, L − E)
        long toMeetSavings = Math.max(0, Math.subtractExact(Math.addExact(l, s), e));

        for (long v : new long[] {c, n, e, simulatedPay, incomeChange, currentNet, newNet, existingDeficit, newDeficit,
                surplusAfterSavings, shortfall, extraMonthly, extraDaily, toBreakEven, toMeetSavings}) {
            SafeAmount.check(v, "income simulation amount");
        }
        RunwayResult runway = RunwayCalculator.calculate(new RunwayInput(in.currentBalance(), in.balanceAsOf(), newPay,
                in.deduction(), l));
        return new Result(c, n, e, simulatedPay, changeType, incomeChange, currentNet, newNet, existingDeficit, newDeficit,
                s, savingsStatus, shortfall, surplusAfterSavings, toBreakEven, toMeetSavings, extraMonthly, extraDaily,
                runway);
    }

    /**
     * 월 소득 N → 회당 지급액. N = C(현재 환산 월 소득)이면 현재 회당 지급액 그대로(E = C), 그 밖은 ⌊N × 12 ÷ 연간 지급 횟수⌋
     * (0 이상 정수 나눗셈 = 버림).
     */
    private static long reverse(long n, long c, long currentPayAmount, long paymentsPerYear) {
        return n == c ? currentPayAmount : Math.multiplyExact(n, 12L) / paymentsPerYear;
    }
}
