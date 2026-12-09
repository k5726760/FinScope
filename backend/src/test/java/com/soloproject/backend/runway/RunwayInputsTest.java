package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.forecast.ForecastView.DataVersions;
import com.soloproject.backend.runway.domain.DailyDeduction;
import com.soloproject.backend.runway.domain.RunwayInput;

/** P6-3 예측 결과 → 계산기 입력 변환 (단위, Spring 없음) */
class RunwayInputsTest {

    private static final DataVersions V = new DataVersions(1, 1, 1);

    @Test
    void analyticsBecomesVariableOnlyWithTheFixedScheduleAndExactValues() {
        RunwayInput in = RunwayInputs.input(RunwayTestViews.analytics(V), RunwayTestViews.monthly(1, 1_234_567));
        assertThat(in.deduction()).isInstanceOf(DailyDeduction.VariableOnly.class);
        DailyDeduction.VariableOnly d = (DailyDeduction.VariableOnly) in.deduction();
        assertThat(d.dailyAverage()).isEqualTo(new BigDecimal("10000.00"));          // 내부 정확값 그대로
        assertThat(d.fixedSchedule()).containsExactly(new DailyDeduction.FixedCharge("Rent", 500_000, 5));
        assertThat(in.longTermMonthlyExpense()).isEqualTo(804_375);                    // 다시 계산하지 않음
        assertThat(in.currentBalance()).isEqualTo(1_234_567);
        assertThat(in.balanceAsOf()).isEqualTo(RunwayTestViews.AS_OF);
        assertThat(in.pay().payday()).isEqualTo(25);
    }

    @Test
    void simpleAverageBecomesTotalExpenseWithoutAnyFixedCharge() {
        RunwayInput in = RunwayInputs.input(RunwayTestViews.simpleAverage(V, "11275.49", 343_201),
                RunwayTestViews.monthly(1, 0));
        assertThat(in.deduction()).isEqualTo(new DailyDeduction.TotalExpense(new BigDecimal("11275.49")));
        assertThat(in.longTermMonthlyExpense()).isEqualTo(343_201);
    }

    @Test
    void snapshotsUseTheirScheduleButTheProfileDate() {
        for (boolean previous : new boolean[] {false, true}) {
            RunwayInput in = RunwayInputs.input(RunwayTestViews.snapshot(new DataVersions(0, 0, 1), V, previous, "9999.99"),
                    RunwayTestViews.biweekly(1, 10));
            assertThat(in.balanceAsOf()).as("previous=" + previous).isEqualTo(RunwayTestViews.AS_OF);   // dataAsOfDate 아님
            assertThat(in.deduction().dailyAverage()).isEqualTo(new BigDecimal("9999.99"));
            assertThat(((DailyDeduction.VariableOnly) in.deduction()).fixedSchedule()).hasSize(1);
            assertThat(in.longTermMonthlyExpense()).isEqualTo(804_375);
            assertThat(in.pay().payAnchorDate()).isEqualTo(LocalDate.of(2019, 9, 27));
        }
    }

    @Test
    void emptyFixedScheduleMeansNoFixedChargeForVariableOnly() {
        var v = RunwayTestViews.analytics(V);
        var noFixed = new com.soloproject.backend.analysis.forecast.ForecastView(v.source(), v.fallbackReason(),
                v.requestedAsOfDate(), v.requestedTargetMonth(), v.resultTargetMonth(), v.snapshotMonth(), v.dataAsOfDate(),
                v.basisStart(), v.basisEnd(), v.basisMonths(), v.observedDays(), v.coverageRatio(),
                v.predictedMonthlyExpense(), v.longTermMonthlyExpense(), true, 0L, List.of(), v.dailyAverage(),
                v.dailyAverageScope(), 0, false, false, V, V, true, true, true, false, v.analysisIntegrity(), false,
                v.analyticsVersion(), null, v.computedAt());
        assertThat(((DailyDeduction.VariableOnly) RunwayInputs.deduction(noFixed)).fixedSchedule()).isEmpty();
    }
}
