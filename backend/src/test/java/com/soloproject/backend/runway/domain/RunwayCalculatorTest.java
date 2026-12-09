package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.runway.domain.DailyDeduction.FixedCharge;
import com.soloproject.backend.runway.domain.DailyDeduction.TotalExpense;
import com.soloproject.backend.runway.domain.DailyDeduction.VariableOnly;

/**
 * P6-1 런웨이 계산기 단위 테스트 (Spring·DB 없음). 기대값은 명세(SPEC §2.3·§3.D)로 손 계산한 값이다.
 * 기준일 2019-10-01이면 계산 기간은 2019-10-02 ~ 2024-09-30(1,826일), 월별 잔액 60개.
 */
class RunwayCalculatorTest {

    private static final LocalDate AS_OF = LocalDate.of(2019, 10, 1);

    private static VariableOnly variable(String avg, FixedCharge... fixed) {
        return new VariableOnly(new BigDecimal(avg), List.of(fixed));
    }

    private static RunwayResult run(LocalDate asOf, long balance, PaySchedule pay, DailyDeduction d, long longTerm) {
        return RunwayCalculator.calculate(new RunwayInput(balance, asOf, pay, d, longTerm));
    }

    private static RunwayResult run(long balance, PaySchedule pay, DailyDeduction d, long longTerm) {
        return run(AS_OF, balance, pay, d, longTerm);
    }

    private static long monthEnd(RunwayResult r, YearMonth month) {
        return r.monthlyBalances().stream().filter(m -> m.month().equals(month)).findFirst().orElseThrow().endBalance();
    }

    @Nested
    class StatusAndDates {

        @Test
        void sustainableWhenNetIsPositiveAndNoDayIsNonPositive() {
            // 1,000,000원, 월급 3,000,000(25일), 변동비 10,000/일. 첫 급여일 10-25의 급여 전 잔액 = 1,000,000 − 24 × 10,000
            RunwayResult r = run(1_000_000, PaySchedule.monthly(3_000_000, 25), variable("10000.00"), 304_375);
            assertThat(r.status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(r.netCashflow()).isEqualTo(3_000_000 - 304_375);
            assertThat(r.minBalance()).isEqualTo(760_000);
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2019, 10, 2));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2024, 9, 30));
            assertThat(monthEnd(r, YearMonth.of(2019, 10))).isEqualTo(1_000_000 - 30 * 10_000 + 3_000_000);
            assertThat(r.shortageDate()).isNull();
            assertThat(r.recoveryDate()).isNull();
            assertThat(r.depletionDate()).isNull();
            assertThat(r.depletionMonth()).isNull();
            assertThat(r.depletesBeyondHorizon()).isFalse();
            assertThat(r.runwayDays()).isNull();
            assertThat(r.runwayMonths()).isNull();
        }

        @Test
        void exactZeroBeforePayIsShortageAndSameDayPayIsRecovery() {
            // 20,000원, 10,000/일, 3일 급여: 10-03 급여 전 정확히 0 → 부족, 급여 뒤 1,000,000 → 같은 날 회복
            RunwayResult r = run(20_000, PaySchedule.monthly(1_000_000, 3), variable("10000.00"), 304_375);
            assertThat(r.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(r.shortageDate()).isEqualTo(LocalDate.of(2019, 10, 3));
            assertThat(r.recoveryDate()).isEqualTo(LocalDate.of(2019, 10, 3));
            assertThat(r.minBalance()).isZero();
            assertThat(r.depletionDate()).isNull();
            assertThat(r.depletionMonth()).isNull();
            assertThat(r.depletesBeyondHorizon()).isFalse();
            assertThat(r.runwayDays()).isNull();
            assertThat(r.runwayMonths()).isNull();
        }

        @Test
        void firstShortageAndFirstRecoveryAreKeptWhenShortageRepeats() {
            // 1,000원, 5일 고정비 500,000, 10일 급여 500,000, 장기 지출 500,000 → net 0(≥ 0)
            // 매달 5일 −499,000(부족), 10일 1,000(회복). 첫 부족 10-05, 첫 회복 10-10, 일중 최저 −499,000 vs 월말 1,000
            RunwayResult r = run(1_000, PaySchedule.monthly(500_000, 10),
                    variable("0", new FixedCharge("Rent", 500_000, 5)), 500_000);
            assertThat(r.netCashflow()).isZero();
            assertThat(r.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(r.shortageDate()).isEqualTo(LocalDate.of(2019, 10, 5));
            assertThat(r.recoveryDate()).isEqualTo(LocalDate.of(2019, 10, 10));
            assertThat(r.minBalance()).isEqualTo(-499_000);
            assertThat(r.monthlyBalances()).allSatisfy(m -> assertThat(m.endBalance()).isEqualTo(1_000));
        }

        @Test
        void zeroBalanceZeroPayZeroExpenseIsShortageFromTheNextDayWithoutRecovery() {
            RunwayResult r = run(0, PaySchedule.monthly(0, 1), variable("0"), 0);
            assertThat(r.netCashflow()).isZero();
            assertThat(r.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(r.shortageDate()).isEqualTo(AS_OF.plusDays(1));   // 기준일 당일이 아니라 다음 날
            assertThat(r.recoveryDate()).isNull();                       // 60개 달력 월 안에 회복 없음
            assertThat(r.minBalance()).isZero();
            assertThat(r.monthlyBalances()).hasSize(60).allSatisfy(m -> assertThat(m.endBalance()).isZero());
        }

        @Test
        void depletingWithinHorizon() {
            // 1,000,000원, 급여 0, 10,000/일 → 100일째(2020-01-09) 0원 = 소진. 100 ÷ 30.4375 = 3.28… → "3.2"
            RunwayResult r = run(1_000_000, PaySchedule.monthly(0, 1), variable("10000.00"), 304_375);
            assertThat(r.netCashflow()).isEqualTo(-304_375);
            assertThat(r.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2020, 1, 9));
            assertThat(r.depletionMonth()).isEqualTo(YearMonth.of(2020, 1));
            assertThat(r.runwayDays()).isEqualTo(100L);
            assertThat(r.runwayMonths()).isEqualByComparingTo("3.2");
            assertThat(r.runwayMonths().scale()).isEqualTo(1);
            assertThat(r.depletesBeyondHorizon()).isFalse();
            assertThat(r.shortageDate()).isNull();
            assertThat(r.recoveryDate()).isNull();
            assertThat(r.minBalance()).isEqualTo(1_000_000 - 1_826L * 10_000);   // 소진 뒤에도 기간 끝까지 계산
        }

        @Test
        void depletingBeyondHorizon() {
            RunwayResult r = run(999_999_999_999L, PaySchedule.monthly(0, 1), variable("1.00"), 31);
            assertThat(r.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(r.depletionDate()).isNull();
            assertThat(r.depletionMonth()).isNull();
            assertThat(r.depletesBeyondHorizon()).isTrue();
            assertThat(r.runwayDays()).isNull();
            assertThat(r.runwayMonths()).isNull();
            assertThat(r.minBalance()).isEqualTo(999_999_999_999L - 1_826);
        }

        @Test
        void depletionOnTheLastDay() {
            // 1,826원, 1원/일 → 마지막 날 2024-09-30에 정확히 0. 1,826 ÷ 30.4375 = 59.99… → "59.9"
            RunwayResult r = run(1_826, PaySchedule.monthly(0, 1), variable("1.00"), 31);
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2024, 9, 30));
            assertThat(r.runwayDays()).isEqualTo(1_826L);
            assertThat(r.runwayMonths()).isEqualByComparingTo("59.9");
            assertThat(r.depletesBeyondHorizon()).isFalse();
        }

        @Test
        void shortageAndRecoveryOnTheLastDay() {
            // 기준일 2018-03-31(말일) → 기간 2018-04-01 ~ 2023-02-28. 월급 1,000(28일), 말일 고정비 1,001(2월은 28일에 급여보다 먼저)
            // 평월은 급여 뒤 결제라 한 달에 1원씩 줄고, 2월(평년)만 결제가 급여 전이라 일중 최저가 낮다.
            // 시작 1,059원 → 2023-02-28 급여 전 1,059 − 58 − 1,001 = 0 → 부족, 같은 날 급여로 회복. 장기 지출 입력 1,000(net 0)
            RunwayResult r = run(LocalDate.of(2018, 3, 31), 1_059, PaySchedule.monthly(1_000, 28),
                    variable("0", new FixedCharge("Sub", 1_001, 31)), 1_000);
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2023, 2, 28));
            assertThat(r.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(r.shortageDate()).isEqualTo(LocalDate.of(2023, 2, 28));
            assertThat(r.recoveryDate()).isEqualTo(LocalDate.of(2023, 2, 28));
            assertThat(r.monthlyBalances().get(0)).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2018, 3), 1_059));
            assertThat(r.monthlyBalances().get(59)).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2023, 2), 1_000));
        }

        @Test
        void startBalanceIsIncludedInMinBalance() {
            // 잔액이 늘기만 하면 최저 잔액 = 시작 잔액
            RunwayResult r = run(5_000, PaySchedule.monthly(1_000_000, 2), variable("0"), 0);
            assertThat(r.status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(r.minBalance()).isEqualTo(5_000);
        }

        @Test
        void longTermExpenseIsUsedAsGivenAndNotRecalculated() {
            RunwayResult r = run(1_000, PaySchedule.monthly(500_000, 1), variable("100.00"), 123_457);
            assertThat(r.longTermMonthlyExpense()).isEqualTo(123_457);
            assertThat(r.netCashflow()).isEqualTo(500_000 - 123_457);
        }
    }

    @Nested
    class PeriodAndPaydays {

        @Test
        void exactlySixtyMonthsFromMidMonth() {
            RunwayResult r = run(LocalDate.of(2019, 10, 15), 1_000, PaySchedule.monthly(0, 1), variable("0"), 0);
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(r.monthlyBalances().get(0).month()).isEqualTo(YearMonth.of(2019, 10));
            assertThat(r.monthlyBalances().get(59).month()).isEqualTo(YearMonth.of(2024, 9));
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2019, 10, 16));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2024, 9, 30));
        }

        @Test
        void asOfOnMonthEndReturnsStartBalanceForTheFirstMonthAndCrossesYear() {
            RunwayResult r = run(LocalDate.of(2019, 12, 31), 7_000, PaySchedule.monthly(0, 1), variable("0"), 0);
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(r.monthlyBalances().get(0)).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2019, 12), 7_000));
            assertThat(r.monthlyBalances().get(1).month()).isEqualTo(YearMonth.of(2020, 1));
            assertThat(r.startDate()).isEqualTo(LocalDate.of(2020, 1, 1));
            assertThat(r.endDate()).isEqualTo(LocalDate.of(2024, 11, 30));
        }

        @Test
        void billingDayBeyondMonthEndIsChargedOnTheLastDay() {
            // 150원, 31일 결제 100원(급여·변동비 없음): 1/31 → 50, 2월 말일 → −50 = 소진
            assertThat(run(LocalDate.of(2020, 1, 15), 150, PaySchedule.monthly(0, 1),
                    variable("0", new FixedCharge("Sub", 100, 31)), 100).depletionDate())
                    .isEqualTo(LocalDate.of(2020, 2, 29));   // 윤년
            assertThat(run(LocalDate.of(2021, 1, 15), 150, PaySchedule.monthly(0, 1),
                    variable("0", new FixedCharge("Sub", 100, 31)), 100).depletionDate())
                    .isEqualTo(LocalDate.of(2021, 2, 28));   // 평년
            assertThat(run(LocalDate.of(2021, 4, 1), 50, PaySchedule.monthly(0, 1),
                    variable("0", new FixedCharge("Sub", 100, 31)), 100).depletionDate())
                    .isEqualTo(LocalDate.of(2021, 4, 30));   // 30일 달
            assertThat(run(LocalDate.of(2021, 5, 1), 50, PaySchedule.monthly(0, 1),
                    variable("0", new FixedCharge("Sub", 100, 31)), 100).depletionDate())
                    .isEqualTo(LocalDate.of(2021, 5, 31));   // 31일 달
        }

        @Test
        void biweeklyPaydaysApplyInBothDirectionsFromTheAnchor() {
            PaySchedule past = PaySchedule.biweekly(1, LocalDate.of(2019, 9, 27));
            assertThat(past.isPayday(LocalDate.of(2019, 10, 11))).isTrue();   // +14
            assertThat(past.isPayday(LocalDate.of(2019, 10, 25))).isTrue();   // +28
            assertThat(past.isPayday(LocalDate.of(2019, 9, 13))).isTrue();    // −14 (음수 차이)
            assertThat(past.isPayday(LocalDate.of(2019, 8, 30))).isTrue();    // −28
            assertThat(past.isPayday(LocalDate.of(2019, 10, 12))).isFalse();
            assertThat(past.isPayday(LocalDate.of(2019, 9, 26))).isFalse();   // −1
            // 미래 anchor(2019-10-11 + 14 × 300일, 기간 밖)도 같은 주기
            PaySchedule future = PaySchedule.biweekly(1, LocalDate.of(2031, 4, 11));
            assertThat(future.isPayday(LocalDate.of(2019, 10, 11))).isTrue();
            assertThat(future.isPayday(LocalDate.of(2019, 10, 12))).isFalse();
            // 먼 과거 anchor(2019-10-11 − 14 × 300일)
            assertThat(PaySchedule.biweekly(1, LocalDate.of(2008, 4, 11)).isPayday(LocalDate.of(2019, 10, 25))).isTrue();
        }

        @Test
        void futureAnchorPaysWithinTheHorizonBeforeTheAnchor() {
            // anchor 2019-10-25(기준일 뒤): 10-11에도 지급되어야 한다. 0원, 변동비 없음 → 10월 말 2 × 1,000
            RunwayResult r = run(0, PaySchedule.biweekly(1_000, LocalDate.of(2019, 10, 25)), variable("0"), 0);
            assertThat(monthEnd(r, YearMonth.of(2019, 10))).isEqualTo(2_000);
            assertThat(r.recoveryDate()).isEqualTo(LocalDate.of(2019, 10, 11));
        }

        @Test
        void biweeklyPaysThreeTimesInSomeMonths() {
            // anchor 2019-10-04 → 11/1·11/15·11/29(3회), 12/13·12/27(2회)
            RunwayResult r = run(LocalDate.of(2019, 10, 31), 100, PaySchedule.biweekly(1_000, LocalDate.of(2019, 10, 4)),
                    variable("0"), 0);
            assertThat(r.monthlyBalances().subList(0, 3)).containsExactly(
                    new RunwayResult.MonthlyBalance(YearMonth.of(2019, 10), 100),
                    new RunwayResult.MonthlyBalance(YearMonth.of(2019, 11), 3_100),
                    new RunwayResult.MonthlyBalance(YearMonth.of(2019, 12), 5_100));
            assertThat(r.monthlyIncome()).isEqualTo(2_166);   // ⌊1,000 × 26 ÷ 12⌋ (기존 PayCycle 규칙)
        }
    }

    @Nested
    class ExpenseScope {

        @Test
        void variableOnlyChargesEachFixedItemOncePerMonth() {
            // 1,000,000원, 100/일, 10일 고정비 50,000: 10월 말 = 1,000,000 − 30 × 100 − 50,000
            RunwayResult r = run(1_000_000, PaySchedule.monthly(0, 1),
                    variable("100.00", new FixedCharge("Insurance", 50_000, 10)), 54_438);
            assertThat(monthEnd(r, YearMonth.of(2019, 10))).isEqualTo(947_000);
            assertThat(monthEnd(r, YearMonth.of(2019, 11))).isEqualTo(947_000 - 30 * 100 - 50_000);
        }

        @Test
        void totalExpenseDeductsOnlyTheDailyAverage() {
            RunwayResult r = run(1_000_000, PaySchedule.monthly(0, 1), new TotalExpense(new BigDecimal("100.00")), 3_044);
            assertThat(monthEnd(r, YearMonth.of(2019, 10))).isEqualTo(1_000_000 - 30 * 100);
        }

        @Test
        void totalExpenseHasNoPlaceForAFixedSchedule() {
            // 구조적 중복 차감 방지: TOTAL_EXPENSE 레코드는 일평균 하나만 가진다
            assertThat(Arrays.stream(TotalExpense.class.getRecordComponents()).map(RecordComponent::getName))
                    .containsExactly("dailyAverage");
            assertThat(DailyDeduction.class.getPermittedSubclasses()).containsExactlyInAnyOrder(
                    VariableOnly.class, TotalExpense.class);
        }

        @Test
        void invalidDeductionsAndSchedulesAreRejected() {
            assertThatThrownBy(() -> variable("-0.01")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TotalExpense(new BigDecimal("0.001"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TotalExpense(null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> new VariableOnly(BigDecimal.ONE, null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> new FixedCharge("x", 1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new FixedCharge("x", 1, 32)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new FixedCharge("x", -1, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(com.soloproject.backend.profile.domain.PayCycle.MONTHLY, 1, 1,
                    LocalDate.of(2019, 1, 1))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(com.soloproject.backend.profile.domain.PayCycle.BIWEEKLY, 1, 1,
                    LocalDate.of(2019, 1, 1))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PaySchedule.monthly(1, 29)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PaySchedule.monthly(MoneyRounding.MAX_INPUT_AMOUNT + 1, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new RunwayInput(-1, AS_OF, PaySchedule.monthly(0, 1), variable("0"), 0))
                    .isInstanceOf(IllegalArgumentException.class);   // 음수 시작 잔액 거부
            assertThatThrownBy(() -> new RunwayInput(MoneyRounding.MAX_INPUT_AMOUNT + 1, AS_OF,
                    PaySchedule.monthly(0, 1), variable("0"), 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Precision {

        @Test
        void dailyAverageIsAccumulatedExactlyWithoutDailyRoundingUp() {
            // 30,001원, 30,000.01/일: 첫날 0.99(양수 유지), 둘째 날 소진. 매일 올림(30,001)이면 첫날 0이 된다
            assertThat(run(30_001, PaySchedule.monthly(0, 1), variable("30000.01"), 913_126).depletionDate())
                    .isEqualTo(LocalDate.of(2019, 10, 3));
            assertThat(run(30_001, PaySchedule.monthly(0, 1), variable("30000.99"), 913_126).depletionDate())
                    .isEqualTo(LocalDate.of(2019, 10, 3));
            // 1원, 0.01/일, 급여 0 → 100일째 소진(매일 올림이면 첫날)
            RunwayResult tiny = run(1, PaySchedule.monthly(0, 1), variable("0.01"), 1);
            assertThat(tiny.depletionDate()).isEqualTo(LocalDate.of(2020, 1, 9));
            assertThat(tiny.runwayDays()).isEqualTo(100L);
        }

        @Test
        void sixtyMonthsAccumulateExactly() {
            // 999,999,999,999 − 30,000.01 × 1,826 = 999,945,219,980.74 → 표시 999,945,219,980
            // (매일 올림이면 999,999,999,999 − 30,001 × 1,826 = 999,945,218,173)
            RunwayResult r = run(999_999_999_999L, PaySchedule.monthly(0, 1), variable("30000.01"), 913_126);
            assertThat(r.monthlyBalances().get(59).endBalance()).isEqualTo(999_945_219_980L);
            assertThat(r.minBalance()).isEqualTo(999_945_219_980L);
        }

        @Test
        void negativeFortyCentsIsAShortageButDisplaysAsZero() {
            // 10원, 10.40/일, 2일 급여 1,000: 10-02 급여 전 −0.40 → 부족, 표시 최저 잔액 0 (0 방향 버림)
            RunwayResult r = run(10, PaySchedule.monthly(1_000, 2), variable("10.40"), 317);
            assertThat(r.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(r.shortageDate()).isEqualTo(LocalDate.of(2019, 10, 2));
            assertThat(r.recoveryDate()).isEqualTo(LocalDate.of(2019, 10, 2));
            assertThat(r.minBalance()).isZero();
        }

        @Test
        void positiveFractionDisplaysAsZeroWithoutBeingAShortage() {
            // 기준일 10-30, 1원, 0.60/일: 10-31 잔액 0.40(양수, 표시 0) → 11-01 −0.20에 소진
            RunwayResult r = run(LocalDate.of(2019, 10, 30), 1, PaySchedule.monthly(0, 1), variable("0.60"), 19);
            assertThat(r.monthlyBalances().get(0)).isEqualTo(new RunwayResult.MonthlyBalance(YearMonth.of(2019, 10), 0));
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2019, 11, 1));
            // 11월 말 1 − 0.60 × 31일(10-31 ~ 11-30) = −17.60 → 표시 −17 (0 방향, FLOOR라면 −18)
            assertThat(r.monthlyBalances().get(1).endBalance()).isEqualTo(-17);
        }

        @Test
        void runwayMonthsTruncatesToOneDecimal() {
            // 2일 → 0.065… → "0.0"
            RunwayResult r = run(30_001, PaySchedule.monthly(0, 1), variable("30000.01"), 913_126);
            assertThat(r.runwayDays()).isEqualTo(2L);
            assertThat(r.runwayMonths()).isEqualByComparingTo("0.0");
            assertThat(r.runwayMonths().scale()).isEqualTo(1);
        }

        @Test
        void displayUsesTheNewDownConstant() {
            assertThat(MoneyRounding.SIMULATED_BALANCE_DISPLAY).isEqualTo(java.math.RoundingMode.DOWN);
            assertThat(RunwayCalculator.display(new BigDecimal("-0.40"))).isZero();
            assertThat(RunwayCalculator.display(new BigDecimal("-1592747.99"))).isEqualTo(-1_592_747);
            assertThat(RunwayCalculator.display(new BigDecimal("3107252.99"))).isEqualTo(3_107_252);
        }
    }

    @Nested
    class SafeRange {

        @Test
        void helperChecksExactValuesOnBothSides() {
            long max = SafeAmount.MAX_SAFE_INTEGER;
            assertThat(max).isEqualTo(9_007_199_254_740_991L);
            assertThat(SafeAmount.check(BigDecimal.valueOf(max), "x")).isEqualByComparingTo(BigDecimal.valueOf(max));
            assertThat(SafeAmount.check(BigDecimal.valueOf(-max), "x")).isEqualByComparingTo(BigDecimal.valueOf(-max));
            assertThat(SafeAmount.check(max, "x")).isEqualTo(max);
            assertThat(SafeAmount.check(-max, "x")).isEqualTo(-max);
            assertOutOfRange(() -> SafeAmount.check(BigDecimal.valueOf(max).add(BigDecimal.ONE), "x"));
            assertOutOfRange(() -> SafeAmount.check(BigDecimal.valueOf(-max).subtract(BigDecimal.ONE), "x"));
            assertOutOfRange(() -> SafeAmount.check(max + 1, "x"));
            assertOutOfRange(() -> SafeAmount.check(-max - 1, "x"));
            // 표시(0 방향 버림)하면 범위 안처럼 보이는 실제 초과값
            assertOutOfRange(() -> SafeAmount.check(new BigDecimal("-9007199254740991.5"), "x"));
            assertOutOfRange(() -> SafeAmount.check(new BigDecimal("9007199254740991.01"), "x"));
        }

        @Test
        void variableExpenseStepStopsWhenTheBalanceLeavesTheRange() {
            // 일평균 999,999,999,999,999.99(NUMERIC(17,2) 최대): 10일째 누적이 −2^53 + 1 아래 → 422 사유
            assertOutOfRange(() -> run(0, PaySchedule.monthly(0, 1), variable("999999999999999.99"), 0));
        }

        @Test
        void fixedChargeStepStopsWhenTheBalanceLeavesTheRange() {
            // 변동비 0, 2일 고정비 2^53 − 1: 10-02는 −(2^53 − 1)(경계, 허용), 11-02 두 번째 결제에서 초과 (방어적 내부 경계)
            assertOutOfRange(() -> run(0, PaySchedule.monthly(0, 1),
                    variable("0", new FixedCharge("Huge", SafeAmount.MAX_SAFE_INTEGER, 2)), 0));
        }

        @Test
        void maximumInputsDoNotLeaveTheRangeOnThePaySide() {
            // 시작 999,999,999,999 + 2주 급여 999,999,999,999 × 131회(10-02부터) = 999,999,999,999 × 132: 범위 안
            RunwayResult r = run(999_999_999_999L, PaySchedule.biweekly(999_999_999_999L, LocalDate.of(2019, 10, 2)),
                    variable("0"), 0);
            assertThat(r.monthlyBalances().get(59).endBalance()).isEqualTo(999_999_999_999L * 132);
        }

        @Test
        void longTermExpenseOutsideTheRangeIsRejected() {
            assertOutOfRange(() -> new RunwayInput(0, AS_OF, PaySchedule.monthly(0, 1), variable("0"),
                    SafeAmount.MAX_SAFE_INTEGER + 1));
        }

        private void assertOutOfRange(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call).isInstanceOfSatisfying(SimulationException.class,
                    e -> assertThat(e.reason()).isEqualTo(SimulationException.Reason.AMOUNT_OUT_OF_RANGE));
        }
    }
}
