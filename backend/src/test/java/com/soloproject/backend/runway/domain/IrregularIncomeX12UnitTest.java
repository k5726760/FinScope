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
import com.soloproject.backend.profile.domain.BudgetBasis;
import com.soloproject.backend.profile.domain.BudgetIncome;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;
import com.soloproject.backend.runway.RunwayResponses;

/**
 * PX X12 비정기 소득(IRREGULAR)·예상 월 소득·예산 산정 근거·소득 유형 전환 (SPEC §10.9 R23·R24, 2026-12-14 V1~V7). Spring·DB 없음.
 * 기대값은 명세 공식으로 따로 계산한 독립값이다(계산기 출력을 기대값으로 쓰지 않는다. 계산 기록:
 * test-evidence/x12-design-review-20261214/10-independent-examples.txt,
 * test-evidence/x12-implementation-verification-20261214/02-independent-expected.txt).
 * 공통 조건(런웨이): 기준일 2024-01-31, 고정비 없음(전체 일평균 d만 매일 차감), 장기 월 지출 L = ⌈d × 30.4375⌉를 입력으로 고정.
 */
class IrregularIncomeX12UnitTest {

    private static final LocalDate AS_OF = LocalDate.of(2024, 1, 31);
    private static final LocalDate ANCHOR_FRI = LocalDate.of(2019, 9, 27);
    private static final WorkDays MON_FRI = WorkDays.fromCodes(List.of("MON", "TUE", "WED", "THU", "FRI"));
    private static final WorkDays MON_WED_FRI = WorkDays.fromCodes(List.of("MON", "WED", "FRI"));
    private static final long MAX = 999_999_999_999L;

    private static DailyDeduction daily(long d) {
        return new DailyDeduction.TotalExpense(BigDecimal.valueOf(d));
    }

    private static RunwayResult runway(long balance, PaySchedule pay, long d, long l) {
        return RunwayCalculator.calculate(new RunwayInput(balance, AS_OF, pay, daily(d), l));
    }

    private static List<Long> firstBalances(RunwayResult r, int n) {
        return r.monthlyBalances().stream().limit(n).map(RunwayResult.MonthlyBalance::endBalance).toList();
    }

    @Nested
    class TypeAndSchedule {

        @Test
        void irregularHasZeroConfirmedIncomeAndNoPayday() {
            assertThat(PayCycle.IRREGULAR.monthlyIncome(0)).isZero();
            assertThat(PayCycle.fromDatabase("IRREGULAR")).isSameAs(PayCycle.IRREGULAR);
            assertThatThrownBy(() -> PayCycle.IRREGULAR.monthlyIncome(1)).isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PayCycle.IRREGULAR.monthlyIncome(0, MON_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);

            PaySchedule irregular = PaySchedule.irregular();
            assertThat(irregular.monthlyIncome()).isZero();
            for (LocalDate d = LocalDate.of(2024, 1, 1); d.getYear() == 2024; d = d.plusDays(1)) {
                assertThat(irregular.isPayday(d)).as(d.toString()).isFalse();   // 예상 소득으로 미래 입금을 만들지 않는다
            }
        }

        @Test
        void irregularRejectsScheduleFieldsAndNonZeroPay() {
            assertThatThrownBy(() -> new PaySchedule(PayCycle.IRREGULAR, 1, null, null))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.IRREGULAR, 0, 25, null))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.IRREGULAR, 0, null, ANCHOR_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new PaySchedule(PayCycle.IRREGULAR, 0, null, null, MON_FRI))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
        }

        /** V2: 같은 유형이고 실제 지급 일정이 같을 때만 같은 일정 (음수 날짜 차이 포함, 유형이 다르면 지급일이 겹쳐도 다름) */
        @Test
        void sameScheduleMeansSameTypeAndSamePaydays() {
            assertThat(PaySchedule.monthly(1, 25).hasSameSchedule(PaySchedule.monthly(9, 25))).isTrue();
            assertThat(PaySchedule.monthly(1, 25).hasSameSchedule(PaySchedule.monthly(1, 10))).isFalse();

            PaySchedule bi = PaySchedule.biweekly(1, ANCHOR_FRI);
            assertThat(bi.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI.plusDays(14)))).isTrue();
            assertThat(bi.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI.minusDays(14)))).isTrue();
            assertThat(bi.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI.minusDays(28 * 10)))).isTrue();
            assertThat(bi.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI.plusDays(7)))).isFalse();
            assertThat(bi.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI.minusDays(7)))).isFalse();

            PaySchedule wk = PaySchedule.weekly(1, ANCHOR_FRI);
            assertThat(wk.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI.plusDays(7)))).isTrue();
            assertThat(wk.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI.minusDays(7)))).isTrue();
            assertThat(wk.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI.minusDays(700)))).isTrue();
            assertThat(wk.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI.plusDays(1)))).isFalse();
            assertThat(wk.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI.minusDays(1)))).isFalse();

            assertThat(PaySchedule.daily(1, MON_WED_FRI)
                    .hasSameSchedule(PaySchedule.daily(1, WorkDays.fromCodes(List.of("FRI", "MON", "WED"))))).isTrue();
            assertThat(PaySchedule.daily(1, MON_WED_FRI).hasSameSchedule(PaySchedule.daily(1, MON_FRI))).isFalse();

            assertThat(PaySchedule.none().hasSameSchedule(PaySchedule.none())).isTrue();
            assertThat(PaySchedule.irregular().hasSameSchedule(PaySchedule.irregular())).isTrue();

            // 유형이 다르면 같은 일정이 아니다 (WEEKLY의 지급일은 BIWEEKLY 지급일을 모두 포함하지만 다르다)
            assertThat(wk.hasSameSchedule(PaySchedule.biweekly(1, ANCHOR_FRI))).isFalse();
            assertThat(bi.hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI))).isFalse();
            assertThat(PaySchedule.none().hasSameSchedule(PaySchedule.irregular())).isFalse();
            assertThat(PaySchedule.irregular().hasSameSchedule(PaySchedule.none())).isFalse();
            assertThat(PaySchedule.daily(1, WorkDays.fromCodes(List.of("FRI")))
                    .hasSameSchedule(PaySchedule.weekly(1, ANCHOR_FRI))).isFalse();
        }
    }

    @Nested
    class BudgetBasisAndDailyBudget {

        @Test
        void irregularUsesExpectedIncomeOnlyWhenEntered() {
            assertThat(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, null))
                    .isEqualTo(new BudgetIncome(0, BudgetBasis.CONFIRMED));
            assertThat(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, 0L))
                    .isEqualTo(new BudgetIncome(0, BudgetBasis.EXPECTED_INCOME));            // 0은 명시값 (null과 다름)
            assertThat(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, 1_000_000L))
                    .isEqualTo(new BudgetIncome(1_000_000, BudgetBasis.EXPECTED_INCOME));
            assertThat(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, MAX))
                    .isEqualTo(new BudgetIncome(MAX, BudgetBasis.EXPECTED_INCOME));
            assertThatThrownBy(() -> BudgetIncome.of(PayCycle.IRREGULAR, 0, null, -1L))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> BudgetIncome.of(PayCycle.IRREGULAR, 0, null, MAX + 1))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> BudgetIncome.of(PayCycle.IRREGULAR, 1, null, 5L))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void otherTypesUseConfirmedIncomeAndRejectExpectedIncome() {
            assertThat(BudgetIncome.of(PayCycle.MONTHLY, 3_000_000, null, null))
                    .isEqualTo(new BudgetIncome(3_000_000, BudgetBasis.CONFIRMED));
            assertThat(BudgetIncome.of(PayCycle.BIWEEKLY, 2_690_000, null, null))
                    .isEqualTo(new BudgetIncome(5_828_333, BudgetBasis.CONFIRMED));
            assertThat(BudgetIncome.of(PayCycle.WEEKLY, 100_000, null, null))
                    .isEqualTo(new BudgetIncome(433_333, BudgetBasis.CONFIRMED));
            assertThat(BudgetIncome.of(PayCycle.DAILY, 100_000, MON_WED_FRI, null))
                    .isEqualTo(new BudgetIncome(1_300_000, BudgetBasis.CONFIRMED));
            assertThat(BudgetIncome.of(PayCycle.NONE, 0, null, null)).isEqualTo(new BudgetIncome(0, BudgetBasis.CONFIRMED));
            for (PayCycle c : List.of(PayCycle.MONTHLY, PayCycle.BIWEEKLY, PayCycle.WEEKLY, PayCycle.NONE)) {
                assertThatThrownBy(() -> BudgetIncome.of(c, 0, null, 0L)).as(c.name())
                        .isExactlyInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> BudgetIncome.of(PayCycle.DAILY, 0, MON_FRI, 0L))
                    .isExactlyInstanceOf(IllegalArgumentException.class);
        }

        /** 독립값: ⌊1,000,000 ÷ 29⌋ = 34,482, ⌊1,000,000 ÷ 30⌋ = 33,333, ⌊(500,000 − 200,000 − 100,000) ÷ 29⌋ = 6,896 */
        @Test
        void dailyBudgetFromExpectedIncomeKeepsTheExistingFormula() {
            BudgetIncome million = BudgetIncome.of(PayCycle.IRREGULAR, 0, null, 1_000_000L);
            assertThat(DailyBudget.daily(million, BigInteger.ZERO, 0, YearMonth.of(2024, 2))).isEqualTo(34_482);
            assertThat(DailyBudget.daily(million, BigInteger.ZERO, 0, YearMonth.of(2024, 4))).isEqualTo(33_333);
            // 사례 ③의 별도 예산 조건 (고정비 200,000, 저축 목표 100,000. 런웨이 계산 조건과 별개)
            assertThat(DailyBudget.daily(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, 500_000L), BigInteger.valueOf(200_000),
                    100_000, YearMonth.of(2024, 2))).isEqualTo(6_896);
            assertThat(DailyBudget.daily(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, MAX), BigInteger.ZERO, 0,
                    YearMonth.of(2024, 2))).isEqualTo(34_482_758_620L);
            // 예상 소득 0·미입력은 예산 0 → 알림 없음
            assertThat(DailyBudget.daily(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, 0L), BigInteger.ZERO, 0,
                    YearMonth.of(2024, 2))).isZero();
            assertThat(DailyBudget.daily(BudgetIncome.of(PayCycle.IRREGULAR, 0, null, null), BigInteger.ZERO, 0,
                    YearMonth.of(2024, 2))).isZero();
            // 같은 금액의 정기 소득과 예산 값은 같고 근거만 다르다 (사례 ⑥)
            BudgetIncome monthly = BudgetIncome.of(PayCycle.MONTHLY, 1_000_000, null, null);
            assertThat(DailyBudget.daily(monthly, BigInteger.ZERO, 0, YearMonth.of(2024, 2))).isEqualTo(34_482);
            assertThat(monthly.basis()).isEqualTo(BudgetBasis.CONFIRMED);
            assertThat(million.basis()).isEqualTo(BudgetBasis.EXPECTED_INCOME);
            // 기존 형태와 같은 결과 (정기 소득 유형)
            assertThat(DailyBudget.daily(PayCycle.MONTHLY, 1_000_000, BigInteger.ZERO, 0, YearMonth.of(2024, 2))).isEqualTo(34_482);
        }
    }

    @Nested
    class ConfirmedRunwayWithExpectedIncome {

        /** 사례 ①·②: 예상 소득과 관계없이 확정 런웨이는 같고(확정 소득 0), 예상 순현금흐름만 다르다 */
        @Test
        void expectedIncomeDoesNotChangeTheConfirmedRunway() {
            RunwayResult r = runway(100_000, PaySchedule.irregular(), 1_000, 30_438);
            assertThat(r.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(r.monthlyIncome()).isZero();
            assertThat(r.netCashflow()).isEqualTo(-30_438);
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2024, 5, 10));
            assertThat(r.depletionMonth()).isEqualTo(YearMonth.of(2024, 5));
            assertThat(r.runwayDays()).isEqualTo(100);
            assertThat(r.runwayMonths().toPlainString()).isEqualTo("3.2");
            assertThat(firstBalances(r, 5)).containsExactly(100_000L, 71_000L, 40_000L, 10_000L, -21_000L);
            assertThat(r.monthlyBalances()).hasSize(60);
            assertThat(r.depletesBeyondHorizon()).isFalse();
            // NONE과 같은 확정 결과 (IRREGULAR를 NONE으로 대신 계산하지 않지만 확정 유입이 없다는 점은 같다)
            assertThat(runway(100_000, PaySchedule.none(), 1_000, 30_438)).isEqualTo(r);

            assertThat(RunwayResponses.expectedNetCashflow(0L, 30_438)).isEqualTo(-30_438);
            assertThat(RunwayResponses.expectedNetCashflow(1_000_000L, 30_438)).isEqualTo(969_562);   // 양수여도 상태는 그대로
            assertThat(RunwayResponses.expectedNetCashflow(null, 30_438)).isNull();
        }

        /** 사례 ③: 예상 500,000 &lt; L 608,750 */
        @Test
        void expectedBelowExpense() {
            RunwayResult r = runway(5_000_000, PaySchedule.irregular(), 20_000, 608_750);
            assertThat(r.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(r.depletionDate()).isEqualTo(LocalDate.of(2024, 10, 7));
            assertThat(r.runwayDays()).isEqualTo(250);
            assertThat(r.runwayMonths().toPlainString()).isEqualTo("8.2");
            assertThat(firstBalances(r, 5)).containsExactly(5_000_000L, 4_420_000L, 3_800_000L, 3_200_000L, 2_580_000L);
            assertThat(RunwayResponses.expectedNetCashflow(500_000L, 608_750)).isEqualTo(-108_750);
        }

        /** 사례 ④: 시작 잔액 0 (지출 양수 → 첫날 소진, 지출 0 → 순현금흐름 0이라 부족·회복 없음) */
        @Test
        void zeroStartingBalance() {
            RunwayResult spend = runway(0, PaySchedule.irregular(), 1_000, 30_438);
            assertThat(spend.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(spend.depletionDate()).isEqualTo(LocalDate.of(2024, 2, 1));
            assertThat(spend.runwayDays()).isEqualTo(1);
            assertThat(spend.runwayMonths().toPlainString()).isEqualTo("0.0");
            assertThat(firstBalances(spend, 5)).containsExactly(0L, -29_000L, -60_000L, -90_000L, -121_000L);

            RunwayResult idle = runway(0, PaySchedule.irregular(), 0, 0);
            assertThat(idle.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(idle.netCashflow()).isZero();
            assertThat(idle.shortageDate()).isEqualTo(LocalDate.of(2024, 2, 1));
            assertThat(idle.recoveryDate()).isNull();
            assertThat(idle.minBalance()).isZero();
        }

        /** 사례 ⑥: 같은 금액의 정기 월급과 비정기 예상 소득의 실제 런웨이 차이 */
        @Test
        void sameAmountRegularVersusIrregular() {
            RunwayResult monthly = runway(100_000, PaySchedule.monthly(1_000_000, 25), 1_000, 30_438);
            assertThat(monthly.status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(monthly.netCashflow()).isEqualTo(969_562);
            assertThat(monthly.minBalance()).isEqualTo(75_000);
            assertThat(firstBalances(monthly, 5)).containsExactly(100_000L, 1_071_000L, 2_040_000L, 3_010_000L, 3_979_000L);

            RunwayResult irregular = runway(100_000, PaySchedule.irregular(), 1_000, 30_438);
            assertThat(irregular.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(irregular.depletionDate()).isEqualTo(LocalDate.of(2024, 5, 10));
            assertThat(RunwayResponses.expectedNetCashflow(1_000_000L, irregular.longTermMonthlyExpense()))
                    .isEqualTo(monthly.netCashflow());   // 숫자는 같지만 참고값이다
        }
    }

    @Nested
    class TypeSwitchSimulation {

        private IncomeSimulation.Result simulate(PaySchedule current, PaySchedule target, long n, long savings, long l) {
            return IncomeSimulation.calculate(new IncomeSimulation.Input(0, AS_OF, current, target, n, savings,
                    daily(0), l));
        }

        private IncomeSimulation.Result simulate(PaySchedule current, PaySchedule target, long n) {
            return simulate(current, target, n, 0, 0);
        }

        @Test
        void monthlyToOtherTypesReverseConvertsWithFloor() {
            PaySchedule monthly = PaySchedule.monthly(3_000_000, 25);
            long[][] cases = {   // {P, E}
                    {692_307, 2_999_997}, {1_384_615, 2_999_999}, {138_461, 2_999_988}, {230_769, 2_999_997}};
            PaySchedule[] targets = {PaySchedule.weekly(0, ANCHOR_FRI), PaySchedule.biweekly(0, ANCHOR_FRI),
                    PaySchedule.daily(0, MON_FRI), PaySchedule.daily(0, MON_WED_FRI)};
            for (int i = 0; i < targets.length; i++) {
                IncomeSimulation.Result r = simulate(monthly, targets[i], 3_000_000);
                assertThat(r.currentMonthlyIncome()).isEqualTo(3_000_000);
                assertThat(r.requestedMonthlyIncome()).isEqualTo(3_000_000);
                assertThat(r.simulatedPayAmount()).as(targets[i].cycle().name()).isEqualTo(cases[i][0]);
                assertThat(r.effectiveMonthlyIncome()).as(targets[i].cycle().name()).isEqualTo(cases[i][1]);
                assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.DECREASE);   // E 기준 (N이 아님)
                assertThat(r.incomeChange()).isEqualTo(cases[i][1] - 3_000_000);
                assertThat(r.newRunway().monthlyIncome()).isEqualTo(cases[i][1]);
                assertThat(r.expectedMonthlyIncome()).isNull();
            }
            // 같은 유형 MONTHLY의 지급일 변경: P = N
            IncomeSimulation.Result payday = simulate(monthly, PaySchedule.monthly(0, 10), 3_000_000);
            assertThat(payday.simulatedPayAmount()).isEqualTo(3_000_000);
            assertThat(payday.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
        }

        @Test
        void weeklyKeepsPayOnlyForTheSameActualSchedule() {
            PaySchedule weekly = PaySchedule.weekly(100_000, ANCHOR_FRI);
            for (PaySchedule same : new PaySchedule[] {weekly, PaySchedule.weekly(0, ANCHOR_FRI.plusDays(7)),
                    PaySchedule.weekly(0, ANCHOR_FRI.minusDays(7)), PaySchedule.weekly(0, ANCHOR_FRI.minusDays(70))}) {
                IncomeSimulation.Result r = simulate(weekly, same, 433_333);
                assertThat(r.simulatedPayAmount()).as(same.payAnchorDate().toString()).isEqualTo(100_000);
                assertThat(r.effectiveMonthlyIncome()).isEqualTo(433_333);
                assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
            }
            IncomeSimulation.Result shifted = simulate(weekly, PaySchedule.weekly(0, ANCHOR_FRI.plusDays(1)), 433_333);
            assertThat(shifted.simulatedPayAmount()).isEqualTo(99_999);
            assertThat(shifted.effectiveMonthlyIncome()).isEqualTo(433_329);
            assertThat(shifted.changeType()).isEqualTo(IncomeSimulation.ChangeType.DECREASE);
            IncomeSimulation.Result back = simulate(weekly, PaySchedule.weekly(0, ANCHOR_FRI.minusDays(1)), 433_333);
            assertThat(back.simulatedPayAmount()).isEqualTo(99_999);

            IncomeSimulation.Result biweekly = simulate(weekly, PaySchedule.biweekly(0, ANCHOR_FRI), 433_333);
            assertThat(biweekly.simulatedPayAmount()).isEqualTo(199_999);
            assertThat(biweekly.effectiveMonthlyIncome()).isEqualTo(433_331);
        }

        @Test
        void biweeklyAndDailyFollowTheSameScheduleRule() {
            PaySchedule bi = PaySchedule.biweekly(2_690_000, ANCHOR_FRI);
            assertThat(simulate(bi, PaySchedule.biweekly(0, ANCHOR_FRI.plusDays(14)), 5_828_333).simulatedPayAmount())
                    .isEqualTo(2_690_000);
            IncomeSimulation.Result offset = simulate(bi, PaySchedule.biweekly(0, ANCHOR_FRI.minusDays(7)), 5_828_333);
            assertThat(offset.simulatedPayAmount()).isEqualTo(2_689_999);
            assertThat(offset.effectiveMonthlyIncome()).isEqualTo(5_828_331);

            PaySchedule mwf = PaySchedule.daily(100_000, MON_WED_FRI);
            IncomeSimulation.Result sameSet = simulate(mwf,
                    PaySchedule.daily(0, WorkDays.fromCodes(List.of("FRI", "WED", "MON"))), 1_300_000);
            assertThat(sameSet.simulatedPayAmount()).isEqualTo(100_000);
            IncomeSimulation.Result monTue = simulate(mwf, PaySchedule.daily(0, WorkDays.fromCodes(List.of("MON", "TUE"))),
                    1_300_000);
            assertThat(monTue.simulatedPayAmount()).isEqualTo(150_000);
            assertThat(monTue.effectiveMonthlyIncome()).isEqualTo(1_300_000);
            IncomeSimulation.Result monFri = simulate(mwf, PaySchedule.daily(0, MON_FRI), 1_300_000);
            assertThat(monFri.simulatedPayAmount()).isEqualTo(60_000);
            assertThat(monFri.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);   // E = C (일정은 달라짐)
        }

        /** V1: 대상 IRREGULAR는 확정 소득 E = 0, N은 예상 참고값만 */
        @Test
        void targetIrregularHasZeroConfirmedIncomeAndReturnsTheReference() {
            IncomeSimulation.Result r = simulate(PaySchedule.monthly(3_000_000, 25), PaySchedule.irregular(), 3_000_000,
                    300_000, 2_000_000);
            assertThat(r.simulatedPayAmount()).isZero();
            assertThat(r.effectiveMonthlyIncome()).isZero();
            assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.STOPPED);
            assertThat(r.incomeChange()).isEqualTo(-3_000_000);
            assertThat(r.newNetCashflow()).isEqualTo(-2_000_000);
            assertThat(r.existingDeficit()).isZero();
            assertThat(r.newMonthlyDeficit()).isEqualTo(2_000_000);
            assertThat(r.extraMonthlyBudget()).isZero();
            assertThat(r.savingsShortfall()).isEqualTo(300_000);
            assertThat(r.requiredReductionToMeetSavings()).isEqualTo(2_300_000);
            assertThat(r.savingsStatus()).isEqualTo(IncomeSimulation.SavingsStatus.NOT_ACHIEVABLE);
            assertThat(r.expectedMonthlyIncome()).isEqualTo(3_000_000);
            assertThat(r.newRunway().monthlyIncome()).isZero();
            assertThat(r.newRunway().monthlyBalances()).allMatch(m -> m.endBalance() == 0);   // 지급 이벤트 없음

            IncomeSimulation.Result zero = simulate(PaySchedule.irregular(), PaySchedule.irregular(), 0);
            assertThat(zero.changeType()).isEqualTo(IncomeSimulation.ChangeType.UNCHANGED);
            assertThat(zero.expectedMonthlyIncome()).isZero();
        }

        @Test
        void targetNoneSupportsOnlyZeroAndIrregularCanSwitchToRegularIncome() {
            IncomeSimulation.Result none = simulate(PaySchedule.monthly(3_000_000, 25), PaySchedule.none(), 0);
            assertThat(none.changeType()).isEqualTo(IncomeSimulation.ChangeType.STOPPED);
            assertThat(none.expectedMonthlyIncome()).isNull();
            assertThatThrownBy(() -> simulate(PaySchedule.monthly(3_000_000, 25), PaySchedule.none(), 1))
                    .isExactlyInstanceOf(IllegalArgumentException.class);

            IncomeSimulation.Result toMonthly = simulate(PaySchedule.irregular(), PaySchedule.monthly(0, 25), 2_500_000, 0,
                    2_000_000);
            assertThat(toMonthly.currentMonthlyIncome()).isZero();
            assertThat(toMonthly.effectiveMonthlyIncome()).isEqualTo(2_500_000);
            assertThat(toMonthly.changeType()).isEqualTo(IncomeSimulation.ChangeType.INCREASE);
            assertThat(toMonthly.existingDeficit()).isEqualTo(2_000_000);
            assertThat(toMonthly.extraMonthlyBudget()).isEqualTo(500_000);
            assertThat(toMonthly.extraDailyBudget()).isEqualTo(16_129);
        }

        @Test
        void savingsAndExtraBudgetUseTheEffectiveIncome() {
            IncomeSimulation.Result r = simulate(PaySchedule.monthly(3_000_000, 25), PaySchedule.weekly(0, ANCHOR_FRI),
                    4_000_000, 300_000, 2_000_000);
            assertThat(r.simulatedPayAmount()).isEqualTo(923_076);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(3_999_996);
            assertThat(r.changeType()).isEqualTo(IncomeSimulation.ChangeType.INCREASE);
            assertThat(r.incomeChange()).isEqualTo(999_996);
            assertThat(r.newNetCashflow()).isEqualTo(1_999_996);
            assertThat(r.extraMonthlyBudget()).isEqualTo(699_996);
            assertThat(r.extraDailyBudget()).isEqualTo(22_580);
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(1_699_996);
            assertThat(r.savingsStatus()).isEqualTo(IncomeSimulation.SavingsStatus.ACHIEVABLE);
        }

        /** 기존 형태(대상 = 현재)는 X11과 같은 결과 */
        @Test
        void inputWithoutTargetKeepsTheCurrentSchedule() {
            PaySchedule weekly = PaySchedule.weekly(100_000, ANCHOR_FRI);
            IncomeSimulation.Result legacy = IncomeSimulation.calculate(new IncomeSimulation.Input(0, AS_OF, weekly, 433_333,
                    0, daily(0), 0));
            assertThat(legacy).isEqualTo(simulate(weekly, weekly, 433_333));
            assertThat(legacy.simulatedPayAmount()).isEqualTo(100_000);
        }
    }
}
