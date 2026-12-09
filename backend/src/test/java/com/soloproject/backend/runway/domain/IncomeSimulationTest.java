package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.runway.domain.DailyDeduction.FixedCharge;
import com.soloproject.backend.runway.domain.DailyDeduction.VariableOnly;
import com.soloproject.backend.runway.domain.IncomeSimulation.ChangeType;
import com.soloproject.backend.runway.domain.IncomeSimulation.SavingsStatus;

/**
 * 소득 시뮬레이션 계산기 (SPEC §3.E, 2026-12-03 P6-7d 개선 WU-C). DB·Spring 없음.
 * <p>
 * 기대값은 구현 결과를 옮겨 적지 않았다. 계산 필드는 승인된 식(설계 문서 §4.2)으로 손 계산했고, 런웨이 월별 잔액 60개는
 * 저장소 밖 독립 오라클(유리수 {@code Fraction} 일자별 시뮬레이션, 계약 정밀도 = 소수 2자리 일평균 22089.13, P6-7d 1원 사례 반영)로
 * 계산했다. 그 오라클 값은 P6-7d 수동 검증의 실제 API 응답(5-1 = 월 3,200,000, 5-2b = 시작 잔액 1,000,000, 5-2c = 월 1,400,000)과도
 * 60개 모두 같다.
 */
class IncomeSimulationTest {

    // ================================================================== P6-7d 수동 검증 조건 (고정)
    private static final LocalDate AS_OF = LocalDate.of(2026, 11, 30);   // 대상 월 2026-11 (30일)
    private static final long L = 1_452_138;                              // 장기 월 지출
    private static final long S = 300_000;                                // 목표 저축
    private static final VariableOnly P6 = new VariableOnly(new BigDecimal("22089.13"), List.of(
            new FixedCharge("월세 관리비", 700_000, 1), new FixedCharge("멜론 스트리밍", 10_900, 10),
            new FixedCharge("SKT 통신요금", 55_000, 15), new FixedCharge("넷플릭스", 13_900, 20)));
    private static final PaySchedule P6_PAY = PaySchedule.monthly(3_200_000, 25);

    private static final long[] BAL_3_600_000 = {
            1500000L, 3635436L, 5770873L, 7972578L, 10108015L, 12265541L, 14400978L, 16558504L,
            18693941L, 20829378L, 22986904L, 25122341L, 27279867L, 29415304L, 31550741L, 33730356L,
            35865793L, 38023319L, 40158756L, 42316282L, 44451719L, 46587156L, 48744682L, 50880119L,
            53037645L, 55173082L, 57308519L, 59510224L, 61645661L, 63803187L, 65938624L, 68096150L,
            70231587L, 72367024L, 74524550L, 76659987L, 78817513L, 80952950L, 83088387L, 85290091L,
            87425528L, 89583054L, 91718491L, 93876017L, 96011454L, 98146891L, 100304418L, 102439854L,
            104597381L, 106732818L, 108868255L, 111069959L, 113205396L, 115362922L, 117498359L, 119655885L,
            121791322L, 123926759L, 126084285L, 128219722L};
    private static final long[] BAL_3_200_000 = {
            1500000L, 3235436L, 4970873L, 6772578L, 8508015L, 10265541L, 12000978L, 13758504L,
            15493941L, 17229378L, 18986904L, 20722341L, 22479867L, 24215304L, 25950741L, 27730356L,
            29465793L, 31223319L, 32958756L, 34716282L, 36451719L, 38187156L, 39944682L, 41680119L,
            43437645L, 45173082L, 46908519L, 48710224L, 50445661L, 52203187L, 53938624L, 55696150L,
            57431587L, 59167024L, 60924550L, 62659987L, 64417513L, 66152950L, 67888387L, 69690091L,
            71425528L, 73183054L, 74918491L, 76676017L, 78411454L, 80146891L, 81904418L, 83639854L,
            85397381L, 87132818L, 88868255L, 90669959L, 92405396L, 94162922L, 95898359L, 97655885L,
            99391322L, 101126759L, 102884285L, 104619722L};
    private static final long[] BAL_2_400_000 = {
            1500000L, 2435436L, 3370873L, 4372578L, 5308015L, 6265541L, 7200978L, 8158504L,
            9093941L, 10029378L, 10986904L, 11922341L, 12879867L, 13815304L, 14750741L, 15730356L,
            16665793L, 17623319L, 18558756L, 19516282L, 20451719L, 21387156L, 22344682L, 23280119L,
            24237645L, 25173082L, 26108519L, 27110224L, 28045661L, 29003187L, 29938624L, 30896150L,
            31831587L, 32767024L, 33724550L, 34659987L, 35617513L, 36552950L, 37488387L, 38490091L,
            39425528L, 40383054L, 41318491L, 42276017L, 43211454L, 44146891L, 45104418L, 46039854L,
            46997381L, 47932818L, 48868255L, 49869959L, 50805396L, 51762922L, 52698359L, 53655885L,
            54591322L, 55526759L, 56484285L, 57419722L};
    private static final long[] BAL_1_400_000 = {
            1500000L, 1435436L, 1370873L, 1372578L, 1308015L, 1265541L, 1200978L, 1158504L,
            1093941L, 1029378L, 986904L, 922341L, 879867L, 815304L, 750741L, 730356L,
            665793L, 623319L, 558756L, 516282L, 451719L, 387156L, 344682L, 280119L,
            237645L, 173082L, 108519L, 110224L, 45661L, 3187L, -61375L, -103849L,
            -168412L, -232975L, -275449L, -340012L, -382486L, -447049L, -511612L, -509908L,
            -574471L, -616945L, -681508L, -723982L, -788545L, -853108L, -895582L, -960145L,
            -1002618L, -1067181L, -1131744L, -1130040L, -1194603L, -1237077L, -1301640L, -1344114L,
            -1408677L, -1473240L, -1515714L, -1580277L};
    private static final long[] BAL_0 = {
            1500000L, 35436L, -1429126L, -2827421L, -4291984L, -5734458L, -7199021L, -8641495L,
            -10106058L, -11570621L, -13013095L, -14477658L, -15920132L, -17384695L, -18849258L, -20269643L,
            -21734206L, -23176680L, -24641243L, -26083717L, -27548280L, -29012843L, -30455317L, -31919880L,
            -33362354L, -34826917L, -36291480L, -37689775L, -39154338L, -40596812L, -42061375L, -43503849L,
            -44968412L, -46432975L, -47875449L, -49340012L, -50782486L, -52247049L, -53711612L, -55109908L,
            -56574471L, -58016945L, -59481508L, -60923982L, -62388545L, -63853108L, -65295582L, -66760145L,
            -68202618L, -69667181L, -71131744L, -72530040L, -73994603L, -75437077L, -76901640L, -78344114L,
            -79808677L, -81273240L, -82715714L, -84180277L};
    private static final long[] BAL_START_1_000_000 = {
            1000000L, 2735436L, 4470873L, 6272578L, 8008015L, 9765541L, 11500978L, 13258504L,
            14993941L, 16729378L, 18486904L, 20222341L, 21979867L, 23715304L, 25450741L, 27230356L,
            28965793L, 30723319L, 32458756L, 34216282L, 35951719L, 37687156L, 39444682L, 41180119L,
            42937645L, 44673082L, 46408519L, 48210224L, 49945661L, 51703187L, 53438624L, 55196150L,
            56931587L, 58667024L, 60424550L, 62159987L, 63917513L, 65652950L, 67388387L, 69190091L,
            70925528L, 72683054L, 74418491L, 76176017L, 77911454L, 79646891L, 81404418L, 83139854L,
            84897381L, 86632818L, 88368255L, 90169959L, 91905396L, 93662922L, 95398359L, 97155885L,
            98891322L, 100626759L, 102384285L, 104119722L};

    private static IncomeSimulation.Result p6(long balance, long requested, long savings) {
        return IncomeSimulation.calculate(new IncomeSimulation.Input(balance, AS_OF, P6_PAY, requested, savings, P6, L));
    }

    private static long[] balances(RunwayResult r) {
        return r.monthlyBalances().stream().mapToLong(RunwayResult.MonthlyBalance::endBalance).toArray();
    }

    /** 단순 입력: 변동비 0원·고정비 없음, 기준일 2019-10-01(31일) */
    private static final LocalDate OCT_1 = LocalDate.of(2019, 10, 1);
    private static final VariableOnly NONE = new VariableOnly(new BigDecimal("0.00"), List.of());

    private static IncomeSimulation.Result simple(PaySchedule pay, long requested, long savings, long longTerm) {
        return IncomeSimulation.calculate(new IncomeSimulation.Input(5_000_000, OCT_1, pay, requested, savings, NONE, longTerm));
    }

    @Nested
    class P6ManualScenarios {

        @Test
        void increaseTo3600000() {
            IncomeSimulation.Result r = p6(1_500_000, 3_600_000, S);
            assertThat(r.changeType()).isEqualTo(ChangeType.INCREASE);
            assertThat(r.currentMonthlyIncome()).isEqualTo(3_200_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(3_600_000);
            assertThat(r.simulatedPayAmount()).isEqualTo(3_600_000);
            assertThat(r.incomeChange()).isEqualTo(400_000);                       // P6-7d 5-3a incomeDelta
            assertThat(r.currentNetCashflow()).isEqualTo(1_747_862);
            assertThat(r.newNetCashflow()).isEqualTo(2_147_862);
            assertThat(r.existingDeficit()).isZero();
            assertThat(r.newMonthlyDeficit()).isZero();
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(1_847_862);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.ACHIEVABLE);
            assertThat(r.savingsShortfall()).isZero();
            assertThat(r.extraMonthlyBudget()).isEqualTo(100_000);                 // P6-7d 5-3a
            assertThat(r.extraDailyBudget()).isEqualTo(3_333);                     // 100,000 ÷ 30 (P6-7d 5-3a)
            assertThat(r.requiredReductionToBreakEven()).isZero();
            assertThat(r.requiredReductionToMeetSavings()).isZero();
            assertThat(r.newRunway().status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(r.newRunway().minBalance()).isEqualTo(167_971);
            assertThat(balances(r.newRunway())).containsExactly(BAL_3_600_000);
        }

        /** 이전 P6-7d 5-3b(목표 저축 null → 0): 추가 월 400,000·일 13,333 */
        @Test
        void increaseWithZeroSavingsMatchesTheEarlierManualResult() {
            IncomeSimulation.Result r = p6(1_500_000, 3_600_000, 0);
            assertThat(r.extraMonthlyBudget()).isEqualTo(400_000);
            assertThat(r.extraDailyBudget()).isEqualTo(13_333);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.NO_TARGET);
        }

        @Test
        void unchangedAt3200000EqualsTheCurrentRunway() {
            IncomeSimulation.Result r = p6(1_500_000, 3_200_000, S);
            assertThat(r.changeType()).isEqualTo(ChangeType.UNCHANGED);
            assertThat(r.incomeChange()).isZero();
            assertThat(r.newNetCashflow()).isEqualTo(1_747_862);
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(1_447_862);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.ACHIEVABLE);
            assertThat(r.extraMonthlyBudget()).isZero();
            assertThat(r.extraDailyBudget()).isZero();
            assertThat(r.newRunway().status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(r.newRunway().minBalance()).isEqualTo(167_971);
            assertThat(balances(r.newRunway())).containsExactly(BAL_3_200_000);   // = P6-7d 5-1 응답 60개
        }

        @Test
        void decreaseTo2400000StaysInSurplus() {
            IncomeSimulation.Result r = p6(1_500_000, 2_400_000, S);
            assertThat(r.changeType()).isEqualTo(ChangeType.DECREASE);
            assertThat(r.incomeChange()).isEqualTo(-800_000);
            assertThat(r.newNetCashflow()).isEqualTo(947_862);
            assertThat(r.newMonthlyDeficit()).isZero();                            // 이전 공식이면 800,000(오류)
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(647_862);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.ACHIEVABLE);
            assertThat(r.savingsShortfall()).isZero();
            assertThat(r.extraMonthlyBudget()).isZero();
            assertThat(r.requiredReductionToBreakEven()).isZero();
            assertThat(r.requiredReductionToMeetSavings()).isZero();
            assertThat(r.newRunway().status()).isEqualTo(RunwayStatus.SUSTAINABLE);
            assertThat(balances(r.newRunway())).containsExactly(BAL_2_400_000);
        }

        @Test
        void decreaseTo1400000TurnsIntoADeficitAndMatchesTheEarlierRunwaySimulation() {
            IncomeSimulation.Result r = p6(1_500_000, 1_400_000, S);
            assertThat(r.changeType()).isEqualTo(ChangeType.DECREASE);
            assertThat(r.incomeChange()).isEqualTo(-1_800_000);
            assertThat(r.newNetCashflow()).isEqualTo(-52_138);
            assertThat(r.newMonthlyDeficit()).isEqualTo(52_138);
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(-352_138);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.NOT_ACHIEVABLE);
            assertThat(r.savingsShortfall()).isEqualTo(300_000);
            assertThat(r.requiredReductionToBreakEven()).isEqualTo(52_138);
            assertThat(r.requiredReductionToMeetSavings()).isEqualTo(352_138);
            assertThat(r.extraMonthlyBudget()).isZero();
            RunwayResult w = r.newRunway();                                        // = P6-7d 5-2c
            assertThat(w.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(w.netCashflow()).isEqualTo(-52_138);
            assertThat(w.depletionDate()).isEqualTo(LocalDate.of(2027, 4, 24));
            assertThat(w.runwayDays()).isEqualTo(145L);
            assertThat(w.runwayMonths()).isEqualByComparingTo("4.7");
            assertThat(w.recoveryDate()).isNull();
            assertThat(w.minBalance()).isEqualTo(-2_847_742);
            assertThat(balances(w)).containsExactly(BAL_1_400_000);
        }

        @Test
        void stoppedAtZero() {
            IncomeSimulation.Result r = p6(1_500_000, 0, S);
            assertThat(r.changeType()).isEqualTo(ChangeType.STOPPED);
            assertThat(r.effectiveMonthlyIncome()).isZero();
            assertThat(r.incomeChange()).isEqualTo(-3_200_000);
            assertThat(r.newNetCashflow()).isEqualTo(-1_452_138);
            assertThat(r.newMonthlyDeficit()).isEqualTo(1_452_138);
            assertThat(r.monthlySurplusAfterSavings()).isEqualTo(-1_752_138);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.NOT_ACHIEVABLE);
            assertThat(r.savingsShortfall()).isEqualTo(300_000);
            assertThat(r.requiredReductionToBreakEven()).isEqualTo(1_452_138);
            assertThat(r.requiredReductionToMeetSavings()).isEqualTo(1_752_138);
            // 지출을 모두 줄여도(L) 목표 저축을 채울 수 없다 → P7은 추가 소득 필요 안내
            assertThat(r.requiredReductionToMeetSavings()).isGreaterThan(L);
            assertThat(r.extraMonthlyBudget()).isZero();
            RunwayResult w = r.newRunway();
            assertThat(w.status()).isEqualTo(RunwayStatus.DEPLETING);
            assertThat(w.depletionDate()).isEqualTo(LocalDate.of(2027, 1, 1));
            assertThat(w.runwayDays()).isEqualTo(32L);
            assertThat(w.runwayMonths()).isEqualByComparingTo("1.0");
            assertThat(w.minBalance()).isEqualTo(-84_180_277);
            assertThat(balances(w)).containsExactly(BAL_0);
        }

        /** 월말 잔액은 흑자지만 급여일 전에 잠깐 부족 (= P6-7d 5-2b) */
        @Test
        void temporaryShortageBeforePayday() {
            IncomeSimulation.Result r = p6(1_000_000, 3_200_000, S);
            RunwayResult w = r.newRunway();
            assertThat(w.status()).isEqualTo(RunwayStatus.CASH_SHORTAGE);
            assertThat(w.shortageDate()).isEqualTo(LocalDate.of(2026, 12, 14));
            assertThat(w.recoveryDate()).isEqualTo(LocalDate.of(2026, 12, 25));
            assertThat(w.minBalance()).isEqualTo(-332_028);
            assertThat(balances(w)).containsExactly(BAL_START_1_000_000);
        }

        /** 목표 저축은 런웨이 잔액에서 빼지 않는다(이중 차감 없음) */
        @Test
        void targetSavingsIsNotDeductedFromTheRunway() {
            assertThat(balances(p6(1_500_000, 1_400_000, 999_999_999_999L).newRunway())).containsExactly(BAL_1_400_000);
            assertThat(balances(p6(1_500_000, 1_400_000, 0).newRunway())).containsExactly(BAL_1_400_000);
        }

        @Test
        void sixtyMonthsFromTheBaseMonth() {
            RunwayResult w = p6(1_500_000, 3_200_000, S).newRunway();
            assertThat(w.monthlyBalances()).hasSize(60);
            assertThat(w.monthlyBalances().getFirst().month()).hasToString("2026-11");
            assertThat(w.monthlyBalances().getLast().month()).hasToString("2031-10");
            assertThat(w.startDate()).isEqualTo(LocalDate.of(2026, 12, 1));
        }
    }

    @Nested
    class CashflowAndSavings {

        @Test
        void bothZeroIsUnchanged() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(0, 25), 0, 0, 100);
            assertThat(r.changeType()).isEqualTo(ChangeType.UNCHANGED);
            assertThat(r.incomeChange()).isZero();
            assertThat(r.newMonthlyDeficit()).isEqualTo(100);
            assertThat(r.existingDeficit()).isEqualTo(100);
        }

        @Test
        void exactBreakEven() {
            IncomeSimulation.Result noTarget = simple(PaySchedule.monthly(3_000_000, 25), 2_000_000, 0, 2_000_000);
            assertThat(noTarget.newNetCashflow()).isZero();
            assertThat(noTarget.newMonthlyDeficit()).isZero();
            assertThat(noTarget.requiredReductionToBreakEven()).isZero();
            assertThat(noTarget.savingsStatus()).isEqualTo(SavingsStatus.NO_TARGET);
            IncomeSimulation.Result target = simple(PaySchedule.monthly(3_000_000, 25), 2_000_000, 100_000, 2_000_000);
            assertThat(target.savingsStatus()).isEqualTo(SavingsStatus.NOT_ACHIEVABLE);
            assertThat(target.savingsShortfall()).isEqualTo(100_000);
            assertThat(target.requiredReductionToMeetSavings()).isEqualTo(100_000);
            assertThat(target.monthlySurplusAfterSavings()).isEqualTo(-100_000);
        }

        @Test
        void savingsExactlyMet() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(3_000_000, 25), 2_100_000, 100_000, 2_000_000);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.ACHIEVABLE);
            assertThat(r.savingsShortfall()).isZero();
            assertThat(r.monthlySurplusAfterSavings()).isZero();
            assertThat(r.requiredReductionToMeetSavings()).isZero();
        }

        /** 목표 저축 0원이어도 적자일 수 있다: NO_TARGET은 양호하다는 뜻이 아니다 */
        @Test
        void noTargetWithADeficit() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(3_000_000, 25), 1_500_000, 0, 2_000_000);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.NO_TARGET);
            assertThat(r.savingsShortfall()).isZero();
            assertThat(r.newMonthlyDeficit()).isEqualTo(500_000);
            assertThat(r.requiredReductionToBreakEven()).isEqualTo(500_000);
            assertThat(r.requiredReductionToMeetSavings()).isEqualTo(500_000);
            assertThat(r.newRunway().status()).isEqualTo(RunwayStatus.DEPLETING);
        }

        @Test
        void increaseClearsAnExistingDeficit() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(1_000_000, 25), 1_500_000, 100_000, 1_200_000);
            assertThat(r.changeType()).isEqualTo(ChangeType.INCREASE);
            assertThat(r.existingDeficit()).isEqualTo(200_000);
            assertThat(r.newMonthlyDeficit()).isZero();
            assertThat(r.extraMonthlyBudget()).isEqualTo(200_000);               // 500,000 − 200,000 − 100,000
            assertThat(r.extraDailyBudget()).isEqualTo(6_451);                    // ÷ 31
        }

        @Test
        void increaseLeavesPartOfTheDeficit() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(1_000_000, 25), 1_200_000, 0, 1_500_000);
            assertThat(r.changeType()).isEqualTo(ChangeType.INCREASE);
            assertThat(r.newMonthlyDeficit()).isEqualTo(300_000);
            assertThat(r.extraMonthlyBudget()).isZero();
        }
    }

    /** 이전 급여 인상 계산(SalarySimulationTest)의 증가 구간 기대값 보존 — MONTHLY·E = N이면 이전 값과 같다 */
    @Nested
    class EarlierSalaryRegression {

        @Test
        void monthlyRaise() {
            IncomeSimulation.Result r = simple(PaySchedule.monthly(3_000_000, 25), 3_500_000, 100_000, 2_000_000);
            assertThat(r.incomeChange()).isEqualTo(500_000);
            assertThat(r.existingDeficit()).isZero();
            assertThat(r.extraMonthlyBudget()).isEqualTo(400_000);
            assertThat(r.extraDailyBudget()).isEqualTo(12_903);
            assertThat(r.newMonthlyDeficit()).isZero();
            assertThat(r.newRunway().netCashflow()).isEqualTo(1_500_000);
        }

        @Test
        void biweeklyDatasetRaise() {
            IncomeSimulation.Result r = simple(PaySchedule.biweekly(2_690_000, LocalDate.of(2019, 9, 27)), 6_500_000, 300_000,
                    2_823_473);
            assertThat(r.currentMonthlyIncome()).isEqualTo(5_828_333);
            assertThat(r.simulatedPayAmount()).isEqualTo(3_000_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(6_500_000);
            assertThat(r.incomeChange()).isEqualTo(671_667);
            assertThat(r.extraMonthlyBudget()).isEqualTo(371_667);
            assertThat(r.extraDailyBudget()).isEqualTo(11_989);
            assertThat(r.newRunway().status()).isEqualTo(RunwayStatus.SUSTAINABLE);
        }

        @Test
        void deficitIsOffsetBeforeTheExtraBudget() {
            PaySchedule pay = PaySchedule.monthly(2_000_000, 25);
            IncomeSimulation.Result partial = simple(pay, 2_500_000, 0, 2_823_473);
            assertThat(partial.existingDeficit()).isEqualTo(823_473);
            assertThat(partial.extraMonthlyBudget()).isZero();
            assertThat(partial.newMonthlyDeficit()).isEqualTo(323_473);           // 이전 remainingDeficit와 같음
            IncomeSimulation.Result covered = simple(pay, 3_000_000, 0, 2_823_473);
            assertThat(covered.extraMonthlyBudget()).isEqualTo(176_527);
            assertThat(covered.extraDailyBudget()).isEqualTo(5_694);
            assertThat(covered.newMonthlyDeficit()).isZero();
            assertThat(simple(pay, 3_000_000, 100_000, 2_823_473).extraMonthlyBudget()).isEqualTo(76_527);
            assertThat(simple(pay, 3_000_000, 500_000, 2_823_473).extraMonthlyBudget()).isZero();
        }

        @Test
        void extraDailyBudgetUsesTheTargetMonthDays() {
            PaySchedule pay = PaySchedule.monthly(1_000_000, 25);
            assertThat(IncomeSimulation.calculate(new IncomeSimulation.Input(5_000_000, LocalDate.of(2020, 2, 10), pay,
                    1_290_000, 0, NONE, 0)).extraDailyBudget()).isEqualTo(10_000);
            assertThat(IncomeSimulation.calculate(new IncomeSimulation.Input(5_000_000, LocalDate.of(2019, 2, 10), pay,
                    1_290_000, 0, NONE, 0)).extraDailyBudget()).isEqualTo(10_357);
            assertThat(IncomeSimulation.calculate(new IncomeSimulation.Input(5_000_000, LocalDate.of(2019, 4, 10), pay,
                    1_290_000, 0, NONE, 0)).extraDailyBudget()).isEqualTo(9_666);
        }
    }

    /** BIWEEKLY 역산·버림 경계 (E 기준 계약, 이전 N 기준과 다른 점을 명시적으로 단언) */
    @Nested
    class BiweeklyBoundaries {

        private final PaySchedule biweekly2690000 = PaySchedule.biweekly(2_690_000, LocalDate.of(2019, 9, 27));

        @Test
        void positiveRequestButZeroEffectiveIncomeIsStopped() {
            for (long n : new long[] {1, 2}) {
                IncomeSimulation.Result r = simple(biweekly2690000, n, 0, 0);
                assertThat(r.requestedMonthlyIncome()).isEqualTo(n);
                assertThat(r.simulatedPayAmount()).isZero();
                assertThat(r.effectiveMonthlyIncome()).isZero();
                assertThat(r.changeType()).isEqualTo(ChangeType.STOPPED);
            }
            IncomeSimulation.Result three = simple(biweekly2690000, 3, 0, 0);          // ⌊36 ÷ 26⌋ = 1 → ⌊26 ÷ 12⌋ = 2
            assertThat(three.simulatedPayAmount()).isEqualTo(1);
            assertThat(three.effectiveMonthlyIncome()).isEqualTo(2);
            assertThat(three.changeType()).isEqualTo(ChangeType.DECREASE);
        }

        @Test
        void requestedAboveTheEffectiveIncome() {
            IncomeSimulation.Result r = simple(biweekly2690000, 6_500_001, 0, 0);
            assertThat(r.requestedMonthlyIncome()).isEqualTo(6_500_001);
            assertThat(r.simulatedPayAmount()).isEqualTo(3_000_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(6_500_000);
            assertThat(r.incomeChange()).isEqualTo(671_667);                      // 이전 N 기준 계약은 671,668
        }

        /** 요청 +1원이지만 회당 지급액·유효 소득이 그대로: UNCHANGED, 추가 예산 0 (이전 N 기준 계약은 증가량 1·예산 계산) */
        @Test
        void aOneWonHigherRequestThatKeepsThePayIsUnchanged() {
            IncomeSimulation.Result r = simple(biweekly2690000, 5_828_334, 0, 0);
            assertThat(r.simulatedPayAmount()).isEqualTo(2_690_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(5_828_333);
            assertThat(r.changeType()).isEqualTo(ChangeType.UNCHANGED);
            assertThat(r.incomeChange()).isZero();
            assertThat(r.extraMonthlyBudget()).isZero();
            IncomeSimulation.Result tiny = simple(PaySchedule.biweekly(12, LocalDate.of(2019, 9, 27)), 27, 0, 27);
            assertThat(tiny.currentMonthlyIncome()).isEqualTo(26);
            assertThat(tiny.effectiveMonthlyIncome()).isEqualTo(26);
            assertThat(tiny.changeType()).isEqualTo(ChangeType.UNCHANGED);
        }

        /*
         * 2026-12-03 WU-C 보완(사용자 승인 선택지 ②): BIWEEKLY에서 현재 환산 월 소득과 같은 금액을 요청하면 기존 회당 지급액을 그대로 쓴다.
         * 이전(같은 날 첫 구현)에는 역산 ⌊N × 12 ÷ 26⌋으로 회당 1,000,000 → 999,999가 되어 DECREASE(−2원)였다.
         */
        private final PaySchedule biweekly1000000 = PaySchedule.biweekly(1_000_000, LocalDate.of(2019, 9, 27));

        @Test
        void requestingTheCurrentIncomeKeepsTheCurrentPayAndTheRunway() {
            IncomeSimulation.Result r = simple(biweekly1000000, 2_166_666, 100_000, 1_500_000);
            assertThat(r.currentMonthlyIncome()).isEqualTo(2_166_666);
            assertThat(r.requestedMonthlyIncome()).isEqualTo(2_166_666);
            assertThat(r.simulatedPayAmount()).isEqualTo(1_000_000);
            assertThat(r.effectiveMonthlyIncome()).isEqualTo(2_166_666);
            assertThat(r.incomeChange()).isZero();
            assertThat(r.changeType()).isEqualTo(ChangeType.UNCHANGED);
            assertThat(r.extraMonthlyBudget()).isZero();
            assertThat(r.newNetCashflow()).isEqualTo(666_666);
            assertThat(r.savingsStatus()).isEqualTo(SavingsStatus.ACHIEVABLE);
            // 같은 기준일·지급 일정·예측·지출이면 현재 런웨이와 상태·60개 월별 잔액이 같다
            RunwayResult current = RunwayCalculator.calculate(new RunwayInput(5_000_000, OCT_1, biweekly1000000, NONE, 1_500_000));
            assertThat(r.newRunway().status()).isEqualTo(current.status());
            assertThat(balances(r.newRunway())).containsExactly(balances(current));
            assertThat(r.newRunway()).isEqualTo(current);
        }

        @Test
        void oneWonBelowOrAboveTheCurrentIncomeUsesTheInverseFormula() {
            IncomeSimulation.Result below = simple(biweekly1000000, 2_166_665, 0, 0);   // ⌊2,166,665 × 12 ÷ 26⌋ = 999,999
            assertThat(below.simulatedPayAmount()).isEqualTo(999_999);
            assertThat(below.effectiveMonthlyIncome()).isEqualTo(2_166_664);
            assertThat(below.changeType()).isEqualTo(ChangeType.DECREASE);
            assertThat(below.incomeChange()).isEqualTo(-2);
            IncomeSimulation.Result above = simple(biweekly1000000, 2_166_667, 0, 0);   // ⌊2,166,667 × 12 ÷ 26⌋ = 1,000,000
            assertThat(above.simulatedPayAmount()).isEqualTo(1_000_000);
            assertThat(above.effectiveMonthlyIncome()).isEqualTo(2_166_666);
            assertThat(above.changeType()).isEqualTo(ChangeType.UNCHANGED);
            // 요청은 다르지만 역산 지급액이 기존과 같은 경우
            IncomeSimulation.Result samePay = simple(biweekly1000000, 2_166_668, 0, 0);
            assertThat(samePay.simulatedPayAmount()).isEqualTo(1_000_000);
            assertThat(samePay.changeType()).isEqualTo(ChangeType.UNCHANGED);
        }

        /** 이전 첫 구현에서 역산으로 지급액이 바뀌던 표본 200개: 같은 소득 요청이면 모두 기존 지급액·UNCHANGED */
        @Test
        void allTwoHundredEarlierSamplesKeepTheirPayForTheSameIncome() {
            int changedByTheInverseFormula = 0;
            for (long pay = 1_000_000; pay < 1_000_200; pay++) {
                PaySchedule current = PaySchedule.biweekly(pay, LocalDate.of(2019, 9, 27));
                long c = current.monthlyIncome();
                if (c * 12 / 26 != pay) {
                    changedByTheInverseFormula++;                                        // 이전 계약이면 지급액이 바뀌던 경우
                }
                IncomeSimulation.Result r = simple(current, c, 0, 0);
                assertThat(r.simulatedPayAmount()).as("pay %d", pay).isEqualTo(pay);
                assertThat(r.effectiveMonthlyIncome()).as("pay %d", pay).isEqualTo(c);
                assertThat(r.changeType()).as("pay %d", pay).isEqualTo(ChangeType.UNCHANGED);
            }
            assertThat(changedByTheInverseFormula).isEqualTo(167);
        }

        @Test
        void zeroPayBoundaries() {
            PaySchedule zero = PaySchedule.biweekly(0, LocalDate.of(2019, 9, 27));
            IncomeSimulation.Result both = simple(zero, 0, 0, 0);
            assertThat(both.simulatedPayAmount()).isZero();
            assertThat(both.changeType()).isEqualTo(ChangeType.UNCHANGED);
            IncomeSimulation.Result stop = simple(biweekly1000000, 0, 0, 0);
            assertThat(stop.simulatedPayAmount()).isZero();
            assertThat(stop.effectiveMonthlyIncome()).isZero();
            assertThat(stop.changeType()).isEqualTo(ChangeType.STOPPED);
        }

        @Test
        void maximumInputBoundary() {
            // 회당 461,538,461,538 → 환산 ⌊× 26 ÷ 12⌋ = 999,999,999,999(입력 상한): 같은 금액 요청은 지급액 유지
            PaySchedule max = PaySchedule.biweekly(461_538_461_538L, LocalDate.of(2019, 9, 27));
            assertThat(max.monthlyIncome()).isEqualTo(MoneyRounding.MAX_INPUT_AMOUNT);
            IncomeSimulation.Result same = simple(max, MoneyRounding.MAX_INPUT_AMOUNT, 0, 0);
            assertThat(same.simulatedPayAmount()).isEqualTo(461_538_461_538L);
            assertThat(same.changeType()).isEqualTo(ChangeType.UNCHANGED);
            // 회당 1원에서 상한 요청: 역산 ⌊999,999,999,999 × 12 ÷ 26⌋ = 461,538,461,538 → 유효 999,999,999,999
            IncomeSimulation.Result up = simple(PaySchedule.biweekly(1, LocalDate.of(2019, 9, 27)), MoneyRounding.MAX_INPUT_AMOUNT,
                    0, 0);
            assertThat(up.simulatedPayAmount()).isEqualTo(461_538_461_538L);
            assertThat(up.effectiveMonthlyIncome()).isEqualTo(MoneyRounding.MAX_INPUT_AMOUNT);
            assertThat(up.changeType()).isEqualTo(ChangeType.INCREASE);
        }

        /** 지급 일정(기준 지급일·14일 간격)은 그대로이고 회당 금액만 바뀐다 */
        @Test
        void thePayScheduleIsKept() {
            IncomeSimulation.Result r = simple(biweekly1000000, 3_000_000, 0, 0);
            RunwayResult expected = RunwayCalculator.calculate(new RunwayInput(5_000_000, OCT_1,
                    biweekly1000000.withPayAmount(r.simulatedPayAmount()), NONE, 0));
            assertThat(r.newRunway()).isEqualTo(expected);
        }

        @Test
        void requestedMinusEffectiveIsAtMostTwoWon() {
            // 회당 지급액 역산·환산만 보면 되므로 표본으로 확인한다(0~300원 전부 + 큰 값들). 전 범위 증명은 설계 문서 §4.1의 전수 계산
            List<Long> samples = new java.util.ArrayList<>();
            for (long n = 0; n <= 300; n++) {
                samples.add(n);
            }
            samples.addAll(List.of(2_166_666L, 2_166_667L, 5_828_333L, 6_500_001L, 999_999_999_997L, 999_999_999_998L,
                    MoneyRounding.MAX_INPUT_AMOUNT));
            for (long n : samples) {
                IncomeSimulation.Result r = simple(biweekly2690000, n, 0, 0);
                assertThat(n - r.effectiveMonthlyIncome()).as("N=%d", n).isBetween(0L, 2L);
            }
        }
    }

    @Nested
    class InputAndRange {

        @Test
        void inputContract() {
            PaySchedule pay = PaySchedule.monthly(1, 25);
            assertThatThrownBy(() -> simple(pay, -1, 0, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> simple(pay, MoneyRounding.MAX_INPUT_AMOUNT + 1, 0, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> simple(pay, 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(simple(pay, MoneyRounding.MAX_INPUT_AMOUNT, MoneyRounding.MAX_INPUT_AMOUNT, 0).effectiveMonthlyIncome())
                    .isEqualTo(MoneyRounding.MAX_INPUT_AMOUNT);
        }

        @Test
        void derivedAmountsBeyondTheSafeIntegerRangeAreRejected() {
            // L + S − E > 2^53 − 1 → 필요 감소액이 안전 정수 범위를 넘는다
            assertThatThrownBy(() -> simple(PaySchedule.monthly(0, 25), 0, MoneyRounding.MAX_INPUT_AMOUNT,
                    SafeAmount.MAX_SAFE_INTEGER))
                    .isInstanceOfSatisfying(SimulationException.class,
                            e -> assertThat(e.reason()).isEqualTo(SimulationException.Reason.AMOUNT_OUT_OF_RANGE));
        }
    }
}
