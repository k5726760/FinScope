package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.forecast.DailyBudget;
import com.soloproject.backend.profile.domain.PayCycle;

/**
 * X10 동작 보존(특성) 테스트: 소득 환산·지급일·일일 예산·소득 시뮬레이션 역환산 (SPEC §3.D·§3.E·§3.F·§10.9).
 * 기대값은 명세 공식을 별도로 계산한 독립값이다(계산기 출력을 기대값으로 쓰지 않는다). X10 리팩터링 전 기존 코드에서 먼저
 * 통과를 확인하고, 리팩터링 뒤 같은 테스트를 그대로 다시 실행한다. Spring·DB 없음.
 */
class IncomeCalculationCharacterizationTest {

    private static final DailyDeduction ZERO = new DailyDeduction.TotalExpense(BigDecimal.ZERO);

    @Nested
    class MonthlyIncomeConversion {

        @Test
        void biweeklyIsFloorOfPayTimes26Over12() {
            long[][] cases = {{0, 0}, {1, 2}, {6, 13}, {100_000, 216_666}, {1_000_000, 2_166_666},
                    {999_999_999_999L, 2_166_666_666_664L}};
            for (long[] c : cases) {
                assertThat(PayCycle.BIWEEKLY.monthlyIncome(c[0])).as("BIWEEKLY %d", c[0]).isEqualTo(c[1]);
                assertThat(PaySchedule.biweekly(c[0], LocalDate.of(2024, 1, 5)).monthlyIncome()).isEqualTo(c[1]);
            }
        }

        @Test
        void monthlyIsThePayAmountItself() {
            for (long p : new long[] {0, 1, 6, 3_000_000, 999_999_999_999L}) {
                assertThat(PayCycle.MONTHLY.monthlyIncome(p)).isEqualTo(p);
                assertThat(PaySchedule.monthly(p, 25).monthlyIncome()).isEqualTo(p);
            }
        }

        @Test
        void everyCurrentCycleHasAConversion() {
            // X12: IRREGULAR 추가는 승인된 의도적 계약 변경 (환산은 IrregularIncomeX12UnitTest에서 0으로 확인)
            assertThat(PayCycle.values()).containsExactly(PayCycle.MONTHLY, PayCycle.BIWEEKLY, PayCycle.WEEKLY, PayCycle.DAILY, PayCycle.NONE,
                    PayCycle.IRREGULAR);
        }
    }

    @Nested
    class Paydays {

        @Test
        void monthlyPaydayMatchesTheDayOfMonthAcrossMonthLengthsAndLeapYears() {
            PaySchedule p = PaySchedule.monthly(1, 28);
            assertThat(p.isPayday(LocalDate.of(2024, 2, 28))).isTrue();
            assertThat(p.isPayday(LocalDate.of(2024, 2, 29))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2023, 2, 28))).isTrue();
            assertThat(p.isPayday(LocalDate.of(2024, 4, 28))).isTrue();
            assertThat(p.isPayday(LocalDate.of(2024, 4, 30))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2024, 12, 28))).isTrue();
            PaySchedule first = PaySchedule.monthly(1, 1);
            assertThat(first.isPayday(LocalDate.of(2025, 1, 1))).isTrue();
            assertThat(first.isPayday(LocalDate.of(2024, 12, 31))).isFalse();
        }

        @Test
        void biweeklyPaydayIsAnchorPlus14nIncludingNegativeN() {
            PaySchedule p = PaySchedule.biweekly(1, LocalDate.of(2024, 12, 27));
            assertThat(p.isPayday(LocalDate.of(2024, 12, 27))).isTrue();   // anchor 당일
            assertThat(p.isPayday(LocalDate.of(2025, 1, 10))).isTrue();    // +14, 연도 전환
            assertThat(p.isPayday(LocalDate.of(2025, 1, 9))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2025, 1, 11))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2024, 12, 13))).isTrue();   // −14
            assertThat(p.isPayday(LocalDate.of(2024, 12, 14))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2023, 12, 29))).isTrue();   // −364 = −26 × 14
            assertThat(p.isPayday(LocalDate.of(2024, 2, 23))).isTrue();    // 윤년 2월
            assertThat(p.isPayday(LocalDate.of(2024, 2, 29))).isFalse();
            assertThat(p.isPayday(LocalDate.of(2024, 3, 1))).isFalse();
        }

        @Test
        void constructorContractsArePreserved() {
            LocalDate anchor = LocalDate.of(2024, 1, 5);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.MONTHLY, 1, 25, anchor))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("MONTHLY requires payday 1..28 and no payAnchorDate");
            assertThatThrownBy(() -> new PaySchedule(PayCycle.MONTHLY, 1, null, null))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("MONTHLY requires payday 1..28 and no payAnchorDate");
            assertThatThrownBy(() -> PaySchedule.monthly(1, 0)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PaySchedule.monthly(1, 29)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.BIWEEKLY, 1, null, null))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("BIWEEKLY requires payAnchorDate and no payday");
            assertThatThrownBy(() -> new PaySchedule(PayCycle.BIWEEKLY, 1, 3, anchor))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("BIWEEKLY requires payAnchorDate and no payday");
            assertThatThrownBy(() -> new PaySchedule(null, 1, 25, null))
                    .isExactlyInstanceOf(NullPointerException.class).hasMessage("cycle");
            assertThatThrownBy(() -> PaySchedule.monthly(-1, 25))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("payAmount must be within 0..999,999,999,999");
            assertThatThrownBy(() -> PaySchedule.biweekly(1_000_000_000_000L, anchor))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            // 공개 구조: 팩토리·withPayAmount가 주기·지급일 필드를 그대로 둔다
            PaySchedule b = PaySchedule.biweekly(7, anchor).withPayAmount(9);
            assertThat(b).isEqualTo(new PaySchedule(PayCycle.BIWEEKLY, 9, null, anchor));
            assertThat(PaySchedule.monthly(7, 25).withPayAmount(0)).isEqualTo(new PaySchedule(PayCycle.MONTHLY, 0, 25, null));
        }
    }

    /** 일평균 0·고정비 없음: 월말 잔액 = 그 달까지의 지급 횟수 × 회당 급여 (시작일 = 기준일 다음 날, 60개월) */
    @Nested
    class RunwayPayEvents {

        private RunwayResult run(PaySchedule pay, LocalDate asOf) {
            return RunwayCalculator.calculate(new RunwayInput(0, asOf, pay, ZERO, 0));
        }

        private static List<Long> balances(RunwayResult r) {
            return r.monthlyBalances().stream().map(RunwayResult.MonthlyBalance::endBalance).toList();
        }

        @Test
        void monthlyPaydayOnTheAsOfDateIsNotCounted() {
            RunwayResult r = run(PaySchedule.monthly(1_000, 28), LocalDate.of(2024, 1, 28));
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2024, 1, 29));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2028, 12, 31));
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(balances(r).subList(0, 4)).containsExactly(0L, 1_000L, 2_000L, 3_000L);   // 2024-02(윤년) 포함
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 12), 59_000));
            assertThat(r.monthlyIncome()).isEqualTo(1_000);
        }

        @Test
        void monthlyFromMonthEndAcrossYearChange() {
            RunwayResult r = run(PaySchedule.monthly(1_000, 1), LocalDate.of(2023, 12, 31));
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2024, 1, 1));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2028, 11, 30));
            assertThat(r.monthlyBalances().getFirst()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2023, 12), 0));
            assertThat(balances(r).subList(0, 4)).containsExactly(0L, 1_000L, 2_000L, 3_000L);
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 11), 59_000));
        }

        @Test
        void biweeklyWithAnchorAfterTheStartCountsEarlierPaydays() {
            RunwayResult r = run(PaySchedule.biweekly(100, LocalDate.of(2024, 3, 1)), LocalDate.of(2024, 1, 31));
            assertThat(r.monthlyBalances()).hasSize(60);
            // 2024-02-02·02-16 → 200, 03-01·03-15·03-29 → 500, 04-12·04-26 → 700
            assertThat(balances(r).subList(0, 4)).containsExactly(0L, 200L, 500L, 700L);
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 12), 12_900));
            assertThat(r.monthlyIncome()).isEqualTo(216);   // ⌊100 × 26 ÷ 12⌋
        }
    }

    @Nested
    class DailyBudgetUsesConvertedIncome {

        @Test
        void dividesByTheRealMonthLengthAndRoundsDown() {
            assertThat(DailyBudget.daily(PayCycle.BIWEEKLY, 100_000, BigInteger.ZERO, 0, YearMonth.of(2024, 2))).isEqualTo(7_471);
            assertThat(DailyBudget.daily(PayCycle.BIWEEKLY, 100_000, BigInteger.ZERO, 0, YearMonth.of(2023, 2))).isEqualTo(7_738);
            assertThat(DailyBudget.daily(PayCycle.BIWEEKLY, 100_000, BigInteger.ZERO, 0, YearMonth.of(2024, 1))).isEqualTo(6_989);
            assertThat(DailyBudget.daily(PayCycle.MONTHLY, 3_100_000, BigInteger.valueOf(1_000_000), 100_000,
                    YearMonth.of(2024, 4))).isEqualTo(66_666);
            assertThat(DailyBudget.daily(PayCycle.MONTHLY, 1_000, BigInteger.valueOf(1_000), 0, YearMonth.of(2024, 4))).isZero();
            assertThat(DailyBudget.daily(PayCycle.BIWEEKLY, 0, BigInteger.ZERO, 0, YearMonth.of(2024, 4))).isZero();
        }
    }

    @Nested
    class IncomeSimulationReverseConversion {

        private IncomeSimulation.Result simulate(PaySchedule current, long requested) {
            return IncomeSimulation.calculate(new IncomeSimulation.Input(0, LocalDate.of(2024, 1, 31), current, requested,
                    0, ZERO, 0));
        }

        private static final PaySchedule BIWEEKLY_100K = PaySchedule.biweekly(100_000, LocalDate.of(2024, 1, 5));

        @Test
        void biweeklySameMonthlyIncomeKeepsTheCurrentPayAmount() {
            IncomeSimulation.Result r = simulate(BIWEEKLY_100K, 216_666);
            assertThat(r.currentMonthlyIncome()).isEqualTo(216_666);
            assertThat(r.simulatedPayAmount()).isEqualTo(100_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(216_666);
            assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
        }

        @Test
        void biweeklyReverseIsFloorOfIncomeTimes12Over26() {
            IncomeSimulation.Result plusOne = simulate(BIWEEKLY_100K, 216_667);
            assertThat(plusOne.simulatedPayAmount()).isEqualTo(100_000);
            assertThat(plusOne.effectiveMonthlyIncome()).isEqualTo(216_666);
            assertThat(plusOne.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);

            IncomeSimulation.Result million = simulate(BIWEEKLY_100K, 1_000_000);
            assertThat(million.simulatedPayAmount()).isEqualTo(461_538);
            assertThat(million.effectiveMonthlyIncome()).isEqualTo(999_999);
            assertThat(million.changeType()).isEqualTo(IncomeSimulation.ChangeType.INCREASE);
            assertThat(million.incomeChange()).isEqualTo(783_333);
            assertThat(million.extraDailyBudget()).isEqualTo(25_268);   // ⌊783,333 ÷ 31⌋
            assertThat(million.newRunway().monthlyIncome()).isEqualTo(999_999);

            IncomeSimulation.Result stop = simulate(BIWEEKLY_100K, 0);
            assertThat(stop.simulatedPayAmount()).isZero();
            assertThat(stop.effectiveMonthlyIncome()).isZero();
            assertThat(stop.changeType()).isEqualTo(IncomeSimulation.ChangeType.STOPPED);

            IncomeSimulation.Result max = simulate(BIWEEKLY_100K, 999_999_999_999L);
            assertThat(max.simulatedPayAmount()).isEqualTo(461_538_461_538L);
            assertThat(max.effectiveMonthlyIncome()).isEqualTo(999_999_999_999L);
            assertThat(max.extraDailyBudget()).isEqualTo(32_258_057_526L);
        }

        @Test
        void monthlyUsesTheRequestedIncomeAsThePayAmount() {
            IncomeSimulation.Result r = simulate(PaySchedule.monthly(3_000_000, 25), 2_500_000);
            assertThat(r.simulatedPayAmount()).isEqualTo(2_500_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(2_500_000);
            assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.DECREASE);
            IncomeSimulation.Result same = simulate(PaySchedule.monthly(3_000_000, 25), 3_000_000);
            assertThat(same.simulatedPayAmount()).isEqualTo(3_000_000);
            assertThat(same.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
        }
    }
}
