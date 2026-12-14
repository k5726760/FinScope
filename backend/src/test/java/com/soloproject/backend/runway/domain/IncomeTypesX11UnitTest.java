package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.forecast.DailyBudget;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * PX X11 소득 유형 WEEKLY·DAILY·NONE의 환산·지급일·런웨이·일일 예산·소득 시뮬레이션 (SPEC §10.9, 2026-12-14 U1~U7).
 * 기대값은 명세 공식으로 따로 계산한 독립값이다(계산기 출력을 기대값으로 쓰지 않는다. 계산 기록:
 * test-evidence/x11-implementation-verification-20261214/02-independent-expected.txt). Spring·DB 없음.
 */
class IncomeTypesX11UnitTest {

    private static final DailyDeduction ZERO = new DailyDeduction.TotalExpense(BigDecimal.ZERO);
    private static final LocalDate ANCHOR_FRI = LocalDate.of(2024, 1, 5);
    private static final WorkDays MON_FRI = WorkDays.fromCodes(List.of("MON", "TUE", "WED", "THU", "FRI"));
    private static final WorkDays MON_WED_FRI = WorkDays.fromCodes(List.of("MON", "WED", "FRI"));
    private static final WorkDays SAT_SUN = WorkDays.fromCodes(List.of("SAT", "SUN"));
    private static final WorkDays ALL = WorkDays.fromCodes(List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"));
    private static final long MAX = 999_999_999_999L;

    @Nested
    class MonthlyIncomeConversion {

        @Test
        void weeklyIsFloorOfPayTimes52Over12() {
            long[][] cases = {{0, 0}, {1, 4}, {3, 13}, {100_000, 433_333}, {1_000_000, 4_333_333}, {MAX, 4_333_333_333_329L}};
            for (long[] c : cases) {
                assertThat(PayCycle.WEEKLY.monthlyIncome(c[0])).as("WEEKLY %d", c[0]).isEqualTo(c[1]);
                assertThat(PaySchedule.weekly(c[0], ANCHOR_FRI).monthlyIncome()).isEqualTo(c[1]);
            }
        }

        @Test
        void dailyIsFloorOfPayTimesWorkDayCountTimes52Over12() {
            long[] expected100k = {433_333, 866_666, 1_300_000, 1_733_333, 2_166_666, 2_600_000, 3_033_333};
            long[] expected1 = {4, 8, 13, 17, 21, 26, 30};
            for (int k = 1; k <= 7; k++) {
                WorkDays w = WorkDays.fromCodes(WorkDays.CODES.subList(0, k));
                assertThat(w.count()).isEqualTo(k);
                assertThat(PayCycle.DAILY.monthlyIncome(100_000, w)).as("k=%d", k).isEqualTo(expected100k[k - 1]);
                assertThat(PayCycle.DAILY.monthlyIncome(1, w)).as("k=%d", k).isEqualTo(expected1[k - 1]);
            }
            assertThat(PayCycle.DAILY.monthlyIncome(0, MON_FRI)).isZero();
            assertThat(PayCycle.DAILY.monthlyIncome(150_000, MON_WED_FRI)).isEqualTo(1_950_000);
            assertThat(PayCycle.DAILY.monthlyIncome(MAX, ALL)).isEqualTo(30_333_333_333_303L);   // 입력 상한보다 크다
            assertThat(PaySchedule.daily(100_000, MON_FRI).monthlyIncome()).isEqualTo(2_166_666);
        }

        @Test
        void noneIsAlwaysZeroAndRequiresAZeroAmount() {
            assertThat(PayCycle.NONE.monthlyIncome(0)).isZero();
            assertThat(PaySchedule.none().monthlyIncome()).isZero();
            assertThatThrownBy(() -> PayCycle.NONE.monthlyIncome(1)).isExactlyInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void workDaysAreRequiredOnlyForDaily() {
            assertThatThrownBy(() -> PayCycle.DAILY.monthlyIncome(1)).isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("DAILY requires workDays");
            assertThatThrownBy(() -> PayCycle.DAILY.monthlyIncome(1, null)).isExactlyInstanceOf(IllegalArgumentException.class);
            for (PayCycle c : List.of(PayCycle.MONTHLY, PayCycle.BIWEEKLY, PayCycle.WEEKLY, PayCycle.NONE)) {
                assertThatThrownBy(() -> c.monthlyIncome(0, MON_FRI)).as(c.name())
                        .isExactlyInstanceOf(IllegalArgumentException.class);
            }
            // 기존 두 주기는 근무 요일 없이 그대로다
            assertThat(PayCycle.MONTHLY.monthlyIncome(3_000_000, null)).isEqualTo(3_000_000);
            assertThat(PayCycle.BIWEEKLY.monthlyIncome(100_000, null)).isEqualTo(216_666);
        }

        @Test
        void everyCycleIsHandledAndUnknownStoredValuesAreRejected() {
            for (PayCycle c : PayCycle.values()) {
                WorkDays w = c == PayCycle.DAILY ? MON_FRI : null;
                assertThat(c.monthlyIncome(0, w)).as(c.name()).isZero();
                assertThat(PayCycle.fromDatabase(c.name())).isSameAs(c);
            }
            assertThatThrownBy(() -> PayCycle.fromDatabase("YEARLY")).isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("pay_cycle contract violation: unsupported stored value");
        }
    }

    @Nested
    class WorkDaysValue {

        @Test
        void bitmaskFollowsMondayToSunday() {
            for (int i = 0; i < 7; i++) {
                assertThat(WorkDays.fromCodes(List.of(WorkDays.CODES.get(i))).mask()).isEqualTo(1 << i);
            }
            assertThat(MON_FRI.mask()).isEqualTo(31);
            assertThat(SAT_SUN.mask()).isEqualTo(96);
            assertThat(ALL.mask()).isEqualTo(127);
            assertThat(MON_WED_FRI.mask()).isEqualTo(1 + 4 + 16);
        }

        @Test
        void orderDoesNotMatterAndCodesComeBackMondayFirst() {
            WorkDays shuffled = WorkDays.fromCodes(List.of("FRI", "MON", "WED"));
            assertThat(shuffled).isEqualTo(MON_WED_FRI);
            assertThat(shuffled.codes()).containsExactly("MON", "WED", "FRI");
            assertThat(WorkDays.fromCodes(List.of("SUN", "SAT")).codes()).containsExactly("SAT", "SUN");
            assertThat(ALL.codes()).containsExactly("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
        }

        @Test
        void rejectsEmptyDuplicateUnknownLowercaseAndNullCodes() {
            List<List<String>> bad = List.of(List.of(), List.of("MON", "MON"), List.of("mon"), List.of("Mon"), List.of("XYZ"),
                    List.of(" MON"), Arrays.asList("MON", null), List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN", "MON"));
            for (List<String> codes : bad) {
                assertThat(WorkDays.isValidCodes(codes)).as(String.valueOf(codes)).isFalse();
                assertThatThrownBy(() -> WorkDays.fromCodes(codes)).isExactlyInstanceOf(IllegalArgumentException.class);
            }
            assertThat(WorkDays.isValidCodes(null)).isFalse();
        }

        @Test
        void databaseMaskBoundaries() {
            assertThat(WorkDays.fromDatabase(null)).isNull();
            assertThat(WorkDays.fromDatabase(1).codes()).containsExactly("MON");
            assertThat(WorkDays.fromDatabase(127)).isEqualTo(ALL);
            for (int bad : new int[] {0, 128, -1}) {
                assertThatThrownBy(() -> WorkDays.fromDatabase(bad)).isExactlyInstanceOf(IllegalArgumentException.class)
                        .hasMessage("work_days contract violation: unsupported stored value");
                assertThatThrownBy(() -> new WorkDays(bad)).isExactlyInstanceOf(IllegalArgumentException.class);
            }
        }

        @Test
        void containsUsesTheRealWeekday() {
            assertThat(MON_FRI.contains(DayOfWeek.FRIDAY)).isTrue();
            assertThat(MON_FRI.contains(DayOfWeek.SATURDAY)).isFalse();
            assertThat(SAT_SUN.contains(DayOfWeek.SUNDAY)).isTrue();
        }
    }

    @Nested
    class Paydays {

        private long count(PaySchedule p, YearMonth m) {
            return m.atDay(1).datesUntil(m.atEndOfMonth().plusDays(1)).filter(p::isPayday).count();
        }

        @Test
        void weeklyIsEverySevenDaysFromTheAnchorIncludingBeforeIt() {
            PaySchedule w = PaySchedule.weekly(1, ANCHOR_FRI);
            assertThat(count(w, YearMonth.of(2024, 1))).isEqualTo(4);
            assertThat(count(w, YearMonth.of(2024, 2))).isEqualTo(4);   // 윤년 2월
            assertThat(count(w, YearMonth.of(2024, 3))).isEqualTo(5);
            assertThat(count(w, YearMonth.of(2024, 12))).isEqualTo(4);
            assertThat(count(w, YearMonth.of(2025, 1))).isEqualTo(5);   // 연도 전환
            assertThat(w.isPayday(LocalDate.of(2023, 12, 29))).isTrue();   // anchor − 7 (음수 날짜 차이)
            assertThat(w.isPayday(LocalDate.of(2023, 12, 30))).isFalse();
            assertThat(w.isPayday(LocalDate.of(2024, 1, 12))).isTrue();
            assertThat(w.isPayday(LocalDate.of(2024, 1, 19))).isTrue();
            assertThat(w.isPayday(LocalDate.of(2024, 1, 20))).isFalse();
            // 14일 주기와 다르다
            assertThat(PaySchedule.biweekly(1, ANCHOR_FRI).isPayday(LocalDate.of(2024, 1, 12))).isFalse();
        }

        @Test
        void dailyPaysOnEachConfiguredWeekdayWithoutHolidayExclusion() {
            PaySchedule d = PaySchedule.daily(1, MON_FRI);
            assertThat(count(d, YearMonth.of(2024, 2))).isEqualTo(21);   // 29일
            assertThat(count(d, YearMonth.of(2023, 2))).isEqualTo(20);   // 28일
            assertThat(count(d, YearMonth.of(2024, 6))).isEqualTo(20);   // 30일
            assertThat(count(d, YearMonth.of(2024, 3))).isEqualTo(21);   // 31일
            assertThat(count(PaySchedule.daily(1, MON_WED_FRI), YearMonth.of(2024, 2))).isEqualTo(12);
            assertThat(count(PaySchedule.daily(1, SAT_SUN), YearMonth.of(2024, 3))).isEqualTo(10);
            assertThat(count(PaySchedule.daily(1, SAT_SUN), YearMonth.of(2024, 2))).isEqualTo(8);
            assertThat(d.isPayday(LocalDate.of(2024, 1, 1))).isTrue();   // 공휴일(신정)도 지급일로 본다
        }

        @Test
        void noneHasNoPaydays() {
            PaySchedule n = PaySchedule.none();
            assertThat(LocalDate.of(2024, 1, 1).datesUntil(LocalDate.of(2025, 1, 1)).anyMatch(n::isPayday)).isFalse();
        }

        @Test
        void fieldCombinationsAreEnforcedPerCycle() {
            assertThatThrownBy(() -> new PaySchedule(PayCycle.WEEKLY, 1, null, null)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.WEEKLY, 1, 25, ANCHOR_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.WEEKLY, 1, null, ANCHOR_FRI, MON_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.DAILY, 1, null, null)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.DAILY, 1, 25, null, MON_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.DAILY, 1, null, ANCHOR_FRI, MON_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.NONE, 1, null, null)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.NONE, 0, 25, null)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.NONE, 0, null, ANCHOR_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.NONE, 0, null, null, MON_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.MONTHLY, 1, 25, null, MON_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.BIWEEKLY, 1, null, ANCHOR_FRI, MON_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PaySchedule.weekly(MAX + 1, ANCHOR_FRI)).isExactlyInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void withPayAmountKeepsTheScheduleAndTheNoneInvariant() {
            assertThat(PaySchedule.daily(10, MON_FRI).withPayAmount(20)).isEqualTo(PaySchedule.daily(20, MON_FRI));
            assertThat(PaySchedule.weekly(10, ANCHOR_FRI).withPayAmount(20)).isEqualTo(PaySchedule.weekly(20, ANCHOR_FRI));
            assertThat(PaySchedule.none().withPayAmount(0)).isEqualTo(PaySchedule.none());
            assertThatThrownBy(() -> PaySchedule.none().withPayAmount(1)).isExactlyInstanceOf(IllegalArgumentException.class);
            // 기존 4개 인자 생성자는 근무 요일 없음과 같다
            assertThat(new PaySchedule(PayCycle.WEEKLY, 1, null, ANCHOR_FRI)).isEqualTo(PaySchedule.weekly(1, ANCHOR_FRI));
        }
    }

    /** 일평균 0·고정비 없음(NONE 지출 사례만 예외): 기준일 2024-01-31, 시작 잔액 0, 60개월 (2024-01 ~ 2028-12) */
    @Nested
    class RunwayPayEvents {

        private static final LocalDate AS_OF = LocalDate.of(2024, 1, 31);

        private RunwayResult run(PaySchedule pay, LocalDate asOf) {
            return RunwayCalculator.calculate(new RunwayInput(0, asOf, pay, ZERO, 0));
        }

        private static List<Long> balances(RunwayResult r) {
            return r.monthlyBalances().stream().map(RunwayResult.MonthlyBalance::endBalance).toList();
        }

        private static long at(RunwayResult r, int year, int month) {
            return r.monthlyBalances().stream().filter(m -> m.month().equals(YearMonth.of(year, month))).findFirst()
                    .orElseThrow().endBalance();
        }

        @Test
        void weeklyAccumulatesFourOrFivePaymentsAMonth() {
            RunwayResult r = run(PaySchedule.weekly(100, ANCHOR_FRI), AS_OF);
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2024, 2, 1));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2028, 12, 31));
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(balances(r).subList(0, 5)).containsExactly(0L, 400L, 900L, 1_300L, 1_800L);
            assertThat(at(r, 2024, 12)).isEqualTo(4_800);
            assertThat(at(r, 2025, 1)).isEqualTo(5_300);
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 12), 25_700));
            assertThat(r.monthlyIncome()).isEqualTo(433);   // ⌊100 × 52 ÷ 12⌋ (실제 지급 합계와 다르다)
        }

        @Test
        void weeklyAnchorAfterTheStartGivesTheSameSchedule() {
            RunwayResult r = run(PaySchedule.weekly(100, LocalDate.of(2024, 3, 8)), AS_OF);   // 같은 요일, 미래 anchor
            assertThat(balances(r).subList(0, 5)).containsExactly(0L, 400L, 900L, 1_300L, 1_800L);
            assertThat(r.monthlyBalances().getLast().endBalance()).isEqualTo(25_700);
        }

        @Test
        void weeklyPaydayOnTheAsOfDateIsNotCounted() {
            RunwayResult r = run(PaySchedule.weekly(100, ANCHOR_FRI), ANCHOR_FRI);   // 기준일이 지급일
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2024, 1, 6));
            assertThat(balances(r).subList(0, 3)).containsExactly(300L, 700L, 1_200L);   // 01-12·19·26만
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 12), 26_000));
        }

        @Test
        void dailyPaysEveryConfiguredWeekday() {
            RunwayResult r = run(PaySchedule.daily(10, MON_FRI), AS_OF);
            assertThat(balances(r).subList(0, 5)).containsExactly(0L, 210L, 420L, 640L, 870L);
            assertThat(at(r, 2024, 12)).isEqualTo(2_390);
            assertThat(r.monthlyBalances().getLast()).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2028, 12), 12_820));
            assertThat(r.monthlyIncome()).isEqualTo(216);   // ⌊10 × 5 × 52 ÷ 12⌋

            RunwayResult weekend = run(PaySchedule.daily(10, SAT_SUN), AS_OF);
            assertThat(balances(weekend).subList(0, 5)).containsExactly(0L, 80L, 180L, 260L, 340L);
            assertThat(weekend.monthlyBalances().getLast().endBalance()).isEqualTo(5_140);
        }

        @Test
        void noneHasNoInflowAtAll() {
            RunwayResult r = run(PaySchedule.none(), AS_OF);
            assertThat(r.monthlyBalances()).hasSize(60).allSatisfy(m -> assertThat(m.endBalance()).isZero());
            assertThat(r.monthlyIncome()).isZero();
        }

        @Test
        void noneWithSpendingDepletesAndIsStillCalculated() {
            RunwayResult r = RunwayCalculator.calculate(new RunwayInput(100_000, AS_OF, PaySchedule.none(),
                    new DailyDeduction.TotalExpense(BigDecimal.valueOf(1_000)), 30_437));
            assertThat(balances(r).subList(0, 6)).containsExactly(100_000L, 71_000L, 40_000L, 10_000L, -21_000L, -51_000L);
            assertThat(r.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(r.netCashflow()).isEqualTo(-30_437);
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2024, 5, 10));
            assertThat(r.runwayDays()).isEqualTo(100L);
            assertThat(r.runwayMonths()).isEqualByComparingTo("3.2");
        }

        @Test
        void existingCyclesAreUnchanged() {
            RunwayResult m = run(PaySchedule.monthly(1_000, 28), LocalDate.of(2024, 1, 28));
            assertThat(m.monthlyBalances().getLast().endBalance()).isEqualTo(59_000);
            RunwayResult b = run(PaySchedule.biweekly(100, LocalDate.of(2024, 3, 1)), AS_OF);
            assertThat(b.monthlyBalances().getLast().endBalance()).isEqualTo(12_900);
        }
    }

    @Nested
    class DailyBudgetUsesConvertedIncome {

        @Test
        void newCyclesUseTheSameMonthLengthDivision() {
            assertThat(DailyBudget.daily(PayCycle.DAILY, 100_000, MON_FRI, BigInteger.ZERO, 0, YearMonth.of(2024, 2)))
                    .isEqualTo(74_712);
            assertThat(DailyBudget.daily(PayCycle.DAILY, 100_000, MON_FRI, BigInteger.ZERO, 0, YearMonth.of(2023, 2)))
                    .isEqualTo(77_380);
            assertThat(DailyBudget.daily(PayCycle.WEEKLY, 100_000, BigInteger.ZERO, 0, YearMonth.of(2024, 1))).isEqualTo(13_978);
            assertThat(DailyBudget.daily(PayCycle.WEEKLY, 100_000, null, BigInteger.valueOf(400_000), 30_000,
                    YearMonth.of(2024, 4))).isEqualTo(111);
            assertThat(DailyBudget.daily(PayCycle.NONE, 0, BigInteger.ZERO, 0, YearMonth.of(2024, 1))).isZero();
        }

        @Test
        void dailyWithoutWorkDaysIsRejected() {
            assertThatThrownBy(() -> DailyBudget.daily(PayCycle.DAILY, 1, BigInteger.ZERO, 0, YearMonth.of(2024, 1)))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class IncomeSimulationReverseConversion {

        private IncomeSimulation.Result simulate(PaySchedule current, long requested) {
            return IncomeSimulation.calculate(new IncomeSimulation.Input(0, LocalDate.of(2024, 1, 31), current, requested,
                    0, ZERO, 0));
        }

        @Test
        void weeklyKeepsThePayAmountForTheSameIncomeAndOtherwiseFloors() {
            PaySchedule w = PaySchedule.weekly(100_000, ANCHOR_FRI);
            IncomeSimulation.Result same = simulate(w, 433_333);
            assertThat(same.currentMonthlyIncome()).isEqualTo(433_333);
            assertThat(same.simulatedPayAmount()).isEqualTo(100_000);
            assertThat(same.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);

            IncomeSimulation.Result plusOne = simulate(w, 433_334);
            assertThat(plusOne.simulatedPayAmount()).isEqualTo(100_000);
            assertThat(plusOne.effectiveMonthlyIncome()).isEqualTo(433_333);
            assertThat(plusOne.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);

            IncomeSimulation.Result million = simulate(w, 1_000_000);
            assertThat(million.simulatedPayAmount()).isEqualTo(230_769);
            assertThat(million.effectiveMonthlyIncome()).isEqualTo(999_999);
            assertThat(million.changeType()).isEqualTo(IncomeSimulation.ChangeType.INCREASE);
            assertThat(million.extraDailyBudget()).isEqualTo(18_279);   // ⌊(999,999 − 433,333) ÷ 31⌋
            assertThat(million.newRunway().monthlyIncome()).isEqualTo(999_999);

            IncomeSimulation.Result stop = simulate(w, 0);
            assertThat(stop.simulatedPayAmount()).isZero();
            assertThat(stop.changeType()).isEqualTo(IncomeSimulation.ChangeType.STOPPED);

            IncomeSimulation.Result max = simulate(w, MAX);
            assertThat(max.simulatedPayAmount()).isEqualTo(230_769_230_769L);
            assertThat(max.effectiveMonthlyIncome()).isEqualTo(MAX);
        }

        @Test
        void dailyUsesTheWorkDayCountAndKeepsTheSchedule() {
            PaySchedule d = PaySchedule.daily(100_000, MON_FRI);
            IncomeSimulation.Result same = simulate(d, 2_166_666);
            assertThat(same.simulatedPayAmount()).isEqualTo(100_000);
            assertThat(same.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);

            IncomeSimulation.Result three = simulate(d, 3_000_000);
            assertThat(three.simulatedPayAmount()).isEqualTo(138_461);
            assertThat(three.effectiveMonthlyIncome()).isEqualTo(2_999_988);

            IncomeSimulation.Result k3 = simulate(PaySchedule.daily(150_000, MON_WED_FRI), 2_000_000);
            assertThat(k3.currentMonthlyIncome()).isEqualTo(1_950_000);
            assertThat(k3.simulatedPayAmount()).isEqualTo(153_846);
            assertThat(k3.effectiveMonthlyIncome()).isEqualTo(1_999_998);

            IncomeSimulation.Result max = simulate(d, MAX);
            assertThat(max.simulatedPayAmount()).isEqualTo(46_153_846_153L);
            assertThat(max.effectiveMonthlyIncome()).isEqualTo(999_999_999_981L);
        }

        @Test
        void noneSupportsOnlyZero() {
            IncomeSimulation.Result r = simulate(PaySchedule.none(), 0);
            assertThat(r.currentMonthlyIncome()).isZero();
            assertThat(r.simulatedPayAmount()).isZero();
            assertThat(r.effectiveMonthlyIncome()).isZero();
            assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
            assertThat(r.newRunway().monthlyIncome()).isZero();
            assertThatThrownBy(() -> simulate(PaySchedule.none(), 1)).isExactlyInstanceOf(IllegalArgumentException.class);
        }
    }

    /** 컴파일 시 빠뜨린 주기 검출과 별개로, 모든 주기가 지급일 판정을 갖는지 */
    @Test
    void everyCycleBuildsASchedule() {
        Predicate<PayCycle> builds = c -> switch (c) {
            case MONTHLY -> PaySchedule.monthly(0, 1) != null;
            case BIWEEKLY -> PaySchedule.biweekly(0, ANCHOR_FRI) != null;
            case WEEKLY -> PaySchedule.weekly(0, ANCHOR_FRI) != null;
            case DAILY -> PaySchedule.daily(0, MON_FRI) != null;
            case NONE -> PaySchedule.none() != null;
            case IRREGULAR -> PaySchedule.irregular() != null;   // PX X12
        };
        assertThat(PayCycle.values()).allMatch(builds);
    }
}
