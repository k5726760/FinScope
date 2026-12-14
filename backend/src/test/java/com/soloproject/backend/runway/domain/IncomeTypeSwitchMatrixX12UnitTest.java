package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;
import com.soloproject.backend.runway.domain.IncomeSimulation.ChangeType;
import com.soloproject.backend.runway.domain.IncomeSimulation.SavingsStatus;

/**
 * PX X12 소득 유형 전환 6×6 전체 조합 (SPEC §10.9 R24·V1~V5, 2026-12-14 필수 검증 보완 승인). 36개 조합 모두 실제 계산 경로
 * {@link IncomeSimulation#calculate}를 호출한다. Spring·DB 없음.
 * <p>기대값은 명세 공식과 실제 달력으로 따로 계산한 독립값이다(운영 코드 미사용. 계산기와 결과:
 * test-evidence/x12-switch-matrix-verification-20261214/10-independent-calculator.py · 11-independent-expected-36.txt ·
 * 12-independent-boundaries.py · 13-independent-boundaries.txt).
 * <p>공통: 잔액 기준일 2024-05-01(5월 31일), 시작 잔액 0, 일평균 차감 0, 장기 월 지출 L = 2,000,000, 목표 저축 S = 300,000.
 * 현재 일정: MONTHLY 3,000,000·25일 / BIWEEKLY 1,400,000·anchor 2024-01-05 / WEEKLY 700,000·anchor 2024-01-05 /
 * DAILY 150,000·월~금 / NONE / IRREGULAR. 대상 일정: 같은 유형이면 현재와 같은 일정, 다르면 MONTHLY 10일 /
 * BIWEEKLY anchor 2024-01-12 / WEEKLY anchor 2024-01-06(토) / DAILY 월·수·금 / NONE / IRREGULAR.
 * 요청 월 소득 N: 대각선은 현재 월 소득 C(정기)·0(NONE)·2,500,000(IRREGULAR), 다른 유형 대상은 정기 2,600,001(역산 버림 확인)·
 * NONE 0·IRREGULAR 2,500,000(예상 소득 양수여도 확정 E = 0).
 * 대상 일정 불변식은 런웨이 5·6월 말 잔액(= 실제 지급 횟수 × P)과 NONE·IRREGULAR의 60개월 잔액 0(지급 이벤트 없음)으로 확인한다.
 */
class IncomeTypeSwitchMatrixX12UnitTest {

    private static final LocalDate AS_OF = LocalDate.of(2024, 5, 1);
    private static final long L = 2_000_000;
    private static final long S = 300_000;
    private static final long MAX = 999_999_999_999L;
    private static final WorkDays MON_FRI = WorkDays.fromCodes(List.of("MON", "TUE", "WED", "THU", "FRI"));
    private static final WorkDays MON_WED_FRI = WorkDays.fromCodes(List.of("MON", "WED", "FRI"));

    /** 독립 기대값 한 줄 (계산기 출력 열 순서와 같다) */
    record Row(PayCycle from, PayCycle to, long n, long c, long p, long e, Long expectedRef, ChangeType changeType,
               long incomeChange, long newNet, long existingDeficit, long newDeficit, SavingsStatus savingsStatus,
               long shortfall, long surplusAfterSavings, long toMeetSavings, long extraMonthly, long extraDaily,
               long mayEndBalance, long juneEndBalance) {
        @Override
        public String toString() {
            return from + " → " + to;
        }
    }

    private static Row row(PayCycle from, PayCycle to, long n, long c, long p, long e, Long ref, ChangeType ct,
                           long incomeChange, long newNet, long existingDeficit, long newDeficit, SavingsStatus st,
                           long shortfall, long surplus, long toMeet, long extra, long extraDaily, long may, long june) {
        return new Row(from, to, n, c, p, e, ref, ct, incomeChange, newNet, existingDeficit, newDeficit, st, shortfall,
                surplus, toMeet, extra, extraDaily, may, june);
    }

    private static final List<Row> MATRIX = List.of(
                row(PayCycle.MONTHLY, PayCycle.MONTHLY, 3_000_000L, 3_000_000L, 3_000_000L, 3_000_000L, null, ChangeType.UNCHANGED, 0L, 1_000_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 700_000L, 0L, 0L, 0L, 3_000_000L, 6_000_000L),
                row(PayCycle.MONTHLY, PayCycle.BIWEEKLY, 2_600_001L, 3_000_000L, 1_200_000L, 2_600_000L, null, ChangeType.DECREASE, -400_000L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 3_600_000L, 6_000_000L),
                row(PayCycle.MONTHLY, PayCycle.WEEKLY, 2_600_001L, 3_000_000L, 600_000L, 2_600_000L, null, ChangeType.DECREASE, -400_000L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_400_000L, 5_400_000L),
                row(PayCycle.MONTHLY, PayCycle.DAILY, 2_600_001L, 3_000_000L, 200_000L, 2_600_000L, null, ChangeType.DECREASE, -400_000L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_600_000L, 5_000_000L),
                row(PayCycle.MONTHLY, PayCycle.NONE, 0L, 3_000_000L, 0L, 0L, null, ChangeType.STOPPED, -3_000_000L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.MONTHLY, PayCycle.IRREGULAR, 2_500_000L, 3_000_000L, 0L, 0L, 2_500_000L, ChangeType.STOPPED, -3_000_000L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.BIWEEKLY, PayCycle.MONTHLY, 2_600_001L, 3_033_333L, 2_600_001L, 2_600_001L, null, ChangeType.DECREASE, -433_332L, 600_001L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_001L, 0L, 0L, 0L, 2_600_001L, 5_200_002L),
                row(PayCycle.BIWEEKLY, PayCycle.BIWEEKLY, 3_033_333L, 3_033_333L, 1_400_000L, 3_033_333L, null, ChangeType.UNCHANGED, 0L, 1_033_333L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 733_333L, 0L, 0L, 0L, 2_800_000L, 5_600_000L),
                row(PayCycle.BIWEEKLY, PayCycle.WEEKLY, 2_600_001L, 3_033_333L, 600_000L, 2_600_000L, null, ChangeType.DECREASE, -433_333L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_400_000L, 5_400_000L),
                row(PayCycle.BIWEEKLY, PayCycle.DAILY, 2_600_001L, 3_033_333L, 200_000L, 2_600_000L, null, ChangeType.DECREASE, -433_333L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_600_000L, 5_000_000L),
                row(PayCycle.BIWEEKLY, PayCycle.NONE, 0L, 3_033_333L, 0L, 0L, null, ChangeType.STOPPED, -3_033_333L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.BIWEEKLY, PayCycle.IRREGULAR, 2_500_000L, 3_033_333L, 0L, 0L, 2_500_000L, ChangeType.STOPPED, -3_033_333L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.WEEKLY, PayCycle.MONTHLY, 2_600_001L, 3_033_333L, 2_600_001L, 2_600_001L, null, ChangeType.DECREASE, -433_332L, 600_001L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_001L, 0L, 0L, 0L, 2_600_001L, 5_200_002L),
                row(PayCycle.WEEKLY, PayCycle.BIWEEKLY, 2_600_001L, 3_033_333L, 1_200_000L, 2_600_000L, null, ChangeType.DECREASE, -433_333L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 3_600_000L, 6_000_000L),
                row(PayCycle.WEEKLY, PayCycle.WEEKLY, 3_033_333L, 3_033_333L, 700_000L, 3_033_333L, null, ChangeType.UNCHANGED, 0L, 1_033_333L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 733_333L, 0L, 0L, 0L, 3_500_000L, 6_300_000L),
                row(PayCycle.WEEKLY, PayCycle.DAILY, 2_600_001L, 3_033_333L, 200_000L, 2_600_000L, null, ChangeType.DECREASE, -433_333L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_600_000L, 5_000_000L),
                row(PayCycle.WEEKLY, PayCycle.NONE, 0L, 3_033_333L, 0L, 0L, null, ChangeType.STOPPED, -3_033_333L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.WEEKLY, PayCycle.IRREGULAR, 2_500_000L, 3_033_333L, 0L, 0L, 2_500_000L, ChangeType.STOPPED, -3_033_333L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.DAILY, PayCycle.MONTHLY, 2_600_001L, 3_250_000L, 2_600_001L, 2_600_001L, null, ChangeType.DECREASE, -649_999L, 600_001L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_001L, 0L, 0L, 0L, 2_600_001L, 5_200_002L),
                row(PayCycle.DAILY, PayCycle.BIWEEKLY, 2_600_001L, 3_250_000L, 1_200_000L, 2_600_000L, null, ChangeType.DECREASE, -650_000L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 3_600_000L, 6_000_000L),
                row(PayCycle.DAILY, PayCycle.WEEKLY, 2_600_001L, 3_250_000L, 600_000L, 2_600_000L, null, ChangeType.DECREASE, -650_000L, 600_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 0L, 0L, 2_400_000L, 5_400_000L),
                row(PayCycle.DAILY, PayCycle.DAILY, 3_250_000L, 3_250_000L, 150_000L, 3_250_000L, null, ChangeType.UNCHANGED, 0L, 1_250_000L, 0L, 0L, SavingsStatus.ACHIEVABLE, 0L, 950_000L, 0L, 0L, 0L, 3_300_000L, 6_300_000L),
                row(PayCycle.DAILY, PayCycle.NONE, 0L, 3_250_000L, 0L, 0L, null, ChangeType.STOPPED, -3_250_000L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.DAILY, PayCycle.IRREGULAR, 2_500_000L, 3_250_000L, 0L, 0L, 2_500_000L, ChangeType.STOPPED, -3_250_000L, -2_000_000L, 0L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.NONE, PayCycle.MONTHLY, 2_600_001L, 0L, 2_600_001L, 2_600_001L, null, ChangeType.INCREASE, 2_600_001L, 600_001L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_001L, 0L, 300_001L, 9_677L, 2_600_001L, 5_200_002L),
                row(PayCycle.NONE, PayCycle.BIWEEKLY, 2_600_001L, 0L, 1_200_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 3_600_000L, 6_000_000L),
                row(PayCycle.NONE, PayCycle.WEEKLY, 2_600_001L, 0L, 600_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 2_400_000L, 5_400_000L),
                row(PayCycle.NONE, PayCycle.DAILY, 2_600_001L, 0L, 200_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 2_600_000L, 5_000_000L),
                row(PayCycle.NONE, PayCycle.NONE, 0L, 0L, 0L, 0L, null, ChangeType.UNCHANGED, 0L, -2_000_000L, 2_000_000L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.NONE, PayCycle.IRREGULAR, 2_500_000L, 0L, 0L, 0L, 2_500_000L, ChangeType.UNCHANGED, 0L, -2_000_000L, 2_000_000L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.IRREGULAR, PayCycle.MONTHLY, 2_600_001L, 0L, 2_600_001L, 2_600_001L, null, ChangeType.INCREASE, 2_600_001L, 600_001L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_001L, 0L, 300_001L, 9_677L, 2_600_001L, 5_200_002L),
                row(PayCycle.IRREGULAR, PayCycle.BIWEEKLY, 2_600_001L, 0L, 1_200_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 3_600_000L, 6_000_000L),
                row(PayCycle.IRREGULAR, PayCycle.WEEKLY, 2_600_001L, 0L, 600_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 2_400_000L, 5_400_000L),
                row(PayCycle.IRREGULAR, PayCycle.DAILY, 2_600_001L, 0L, 200_000L, 2_600_000L, null, ChangeType.INCREASE, 2_600_000L, 600_000L, 2_000_000L, 0L, SavingsStatus.ACHIEVABLE, 0L, 300_000L, 0L, 300_000L, 9_677L, 2_600_000L, 5_000_000L),
                row(PayCycle.IRREGULAR, PayCycle.NONE, 0L, 0L, 0L, 0L, null, ChangeType.UNCHANGED, 0L, -2_000_000L, 2_000_000L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L),
                row(PayCycle.IRREGULAR, PayCycle.IRREGULAR, 2_500_000L, 0L, 0L, 0L, 2_500_000L, ChangeType.UNCHANGED, 0L, -2_000_000L, 2_000_000L, 2_000_000L, SavingsStatus.NOT_ACHIEVABLE, 300_000L, -2_300_000L, 2_300_000L, 0L, 0L, 0L, 0L));

    static Stream<Arguments> matrix() {
        return MATRIX.stream().map(r -> Arguments.of(r.from(), r.to(), r));
    }

    /** 현재 일정 (회당 금액 포함) */
    static PaySchedule current(PayCycle cycle) {
        return switch (cycle) {
            case MONTHLY -> PaySchedule.monthly(3_000_000, 25);
            case BIWEEKLY -> PaySchedule.biweekly(1_400_000, LocalDate.of(2024, 1, 5));
            case WEEKLY -> PaySchedule.weekly(700_000, LocalDate.of(2024, 1, 5));
            case DAILY -> PaySchedule.daily(150_000, MON_FRI);
            case NONE -> PaySchedule.none();
            case IRREGULAR -> PaySchedule.irregular();
        };
    }

    /** 대상 일정 (회당 금액은 쓰지 않으므로 0) */
    static PaySchedule target(PayCycle from, PayCycle to) {
        if (from == to) {
            PaySchedule same = current(from);
            return new PaySchedule(same.cycle(), 0, same.payday(), same.payAnchorDate(), same.workDays());
        }
        return switch (to) {
            case MONTHLY -> PaySchedule.monthly(0, 10);
            case BIWEEKLY -> PaySchedule.biweekly(0, LocalDate.of(2024, 1, 12));
            case WEEKLY -> PaySchedule.weekly(0, LocalDate.of(2024, 1, 6));
            case DAILY -> PaySchedule.daily(0, MON_WED_FRI);
            case NONE -> PaySchedule.none();
            case IRREGULAR -> PaySchedule.irregular();
        };
    }

    private static IncomeSimulation.Result simulate(PaySchedule current, PaySchedule target, long n) {
        return IncomeSimulation.calculate(new IncomeSimulation.Input(0, AS_OF, current, target, n, S,
                new DailyDeduction.TotalExpense(BigDecimal.ZERO), L));
    }

    @Test
    void matrixHasEveryOneOfTheThirtySixPairsOnce() {
        Set<List<PayCycle>> pairs = new HashSet<>();
        for (Row r : MATRIX) {
            assertThat(pairs.add(List.of(r.from(), r.to()))).as("duplicate %s", r).isTrue();
        }
        assertThat(pairs).hasSize(36);
        for (PayCycle a : EnumSet.allOf(PayCycle.class)) {
            for (PayCycle b : EnumSet.allOf(PayCycle.class)) {
                assertThat(pairs).as("%s → %s", a, b).contains(List.of(a, b));
            }
        }
    }

    @ParameterizedTest(name = "[{index}] {0} → {1}")
    @MethodSource("matrix")
    void switchMatchesTheIndependentValues(PayCycle from, PayCycle to, Row x) {
        PaySchedule cur = current(from);
        PaySchedule tgt = target(from, to);
        assertThat(cur.cycle()).isEqualTo(from);
        assertThat(tgt.cycle()).isEqualTo(to);
        IncomeSimulation.Result r = simulate(cur, tgt, x.n());

        assertThat(r.requestedMonthlyIncome()).as("N").isEqualTo(x.n());
        assertThat(r.currentMonthlyIncome()).as("C").isEqualTo(x.c());
        assertThat(r.simulatedPayAmount()).as("P").isEqualTo(x.p());
        assertThat(r.effectiveMonthlyIncome()).as("E").isEqualTo(x.e());
        assertThat(r.expectedMonthlyIncome()).as("expected reference").isEqualTo(x.expectedRef());
        assertThat(r.changeType()).as("changeType").isEqualTo(x.changeType());
        assertThat(r.incomeChange()).as("E − C").isEqualTo(x.incomeChange());
        assertThat(r.currentNetCashflow()).as("C − L").isEqualTo(x.c() - L);
        assertThat(r.newNetCashflow()).as("E − L").isEqualTo(x.newNet());
        assertThat(r.existingDeficit()).isEqualTo(x.existingDeficit());
        assertThat(r.newMonthlyDeficit()).isEqualTo(x.newDeficit());
        assertThat(r.targetSavings()).isEqualTo(S);
        assertThat(r.savingsStatus()).isEqualTo(x.savingsStatus());
        assertThat(r.savingsShortfall()).isEqualTo(x.shortfall());
        assertThat(r.monthlySurplusAfterSavings()).isEqualTo(x.surplusAfterSavings());
        assertThat(r.requiredReductionToBreakEven()).isEqualTo(x.newDeficit());
        assertThat(r.requiredReductionToMeetSavings()).isEqualTo(x.toMeetSavings());
        assertThat(r.extraMonthlyBudget()).isEqualTo(x.extraMonthly());
        assertThat(r.extraDailyBudget()).isEqualTo(x.extraDaily());

        // 대상 유형의 지급 일정 불변식: 새 런웨이는 대상 일정·P로 실제 지급한다 (예상 소득은 지급하지 않는다)
        RunwayResult runway = r.newRunway();
        assertThat(runway.monthlyIncome()).as("runway income = E").isEqualTo(x.e());
        assertThat(runway.monthlyBalances()).hasSize(60);
        assertThat(runway.monthlyBalances().get(0).endBalance()).as("2024-05 end").isEqualTo(x.mayEndBalance());
        assertThat(runway.monthlyBalances().get(1).endBalance()).as("2024-06 end").isEqualTo(x.juneEndBalance());
        if (to == PayCycle.NONE || to == PayCycle.IRREGULAR) {
            assertThat(runway.monthlyBalances()).allSatisfy(m -> assertThat(m.endBalance()).isZero());
        }
    }

    /** 0원: 정기 유형 대상은 P = 0·E = 0·STOPPED (현재 MONTHLY 3,000,000) */
    @Test
    void zeroRequestedIncomeStopsEveryRegularTarget() {
        PaySchedule cur = current(PayCycle.MONTHLY);
        for (PayCycle to : List.of(PayCycle.MONTHLY, PayCycle.BIWEEKLY, PayCycle.WEEKLY, PayCycle.DAILY)) {
            IncomeSimulation.Result r = simulate(cur, target(PayCycle.NONE, to), 0);   // 다른 유형 대상 일정 (MONTHLY는 10일)
            assertThat(r.simulatedPayAmount()).as(to.name()).isZero();
            assertThat(r.effectiveMonthlyIncome()).as(to.name()).isZero();
            assertThat(r.changeType()).as(to.name()).isEqualTo(ChangeType.STOPPED);
            assertThat(r.newRunway().monthlyBalances()).allSatisfy(m -> assertThat(m.endBalance()).isZero());
        }
    }

    /** 최대 금액: 역산·재환산이 안전 정수 범위 안에서 정확하다 (13-independent-boundaries.txt) */
    @Test
    void maximumRequestedIncomeReverseConvertsForEveryRegularTarget() {
        PaySchedule cur = current(PayCycle.MONTHLY);
        Object[][] cases = {
                {PaySchedule.monthly(0, 10), 999_999_999_999L},
                {PaySchedule.biweekly(0, LocalDate.of(2024, 1, 12)), 461_538_461_538L},
                {PaySchedule.weekly(0, LocalDate.of(2024, 1, 6)), 230_769_230_769L},
                {PaySchedule.daily(0, WorkDays.fromCodes(List.of("MON"))), 230_769_230_769L},
                {PaySchedule.daily(0, WorkDays.fromCodes(List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"))),
                        32_967_032_967L}};
        for (Object[] c : cases) {
            PaySchedule tgt = (PaySchedule) c[0];
            IncomeSimulation.Result r = simulate(cur, tgt, MAX);
            assertThat(r.simulatedPayAmount()).as(tgt.toString()).isEqualTo((long) c[1]);
            assertThat(r.effectiveMonthlyIncome()).as(tgt.toString()).isEqualTo(MAX);
            assertThat(r.changeType()).isEqualTo(ChangeType.INCREASE);
            assertThat(r.newRunway().monthlyBalances()).hasSize(60);
        }
        IncomeSimulation.Result irregular = simulate(cur, PaySchedule.irregular(), MAX);
        assertThat(irregular.effectiveMonthlyIncome()).isZero();
        assertThat(irregular.expectedMonthlyIncome()).isEqualTo(MAX);
    }
}
