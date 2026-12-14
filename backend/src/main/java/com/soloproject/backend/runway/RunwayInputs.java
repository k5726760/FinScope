package com.soloproject.backend.runway;

import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.runway.domain.DailyDeduction;
import com.soloproject.backend.runway.domain.PaySchedule;
import com.soloproject.backend.runway.domain.RunwayInput;

/**
 * 예측 결과 + 프로필(또는 가정값을 덮어쓴 사본) → P6-1 계산기 입력 (P6-3, SPEC §3.D·§1.4). 순수 변환.
 * <ul>
 *   <li>VARIABLE_ONLY → {@link DailyDeduction.VariableOnly}(변동비 일평균 + 고정비 일정), TOTAL_EXPENSE →
 *       {@link DailyDeduction.TotalExpense}(전체 일평균만, 고정비 일정 없음).</li>
 *   <li>일평균은 내부 {@link ForecastView#dailyAverage()}(소수 2자리 정확값)를 그대로 쓴다. 공개 표시 문자열을 다시 읽지 않는다.</li>
 *   <li>장기 예상 지출은 {@link ForecastView#longTermMonthlyExpense()} 그대로. 다시 계산하거나 고정비를 다시 더하지 않는다.
 *       이상 지출은 예측에서 이미 빠져 있다.</li>
 *   <li>시작 잔액·기준일·급여는 프로필 사본에서 온다. 스냅샷의 {@code dataAsOfDate}를 기준일로 쓰지 않는다.</li>
 * </ul>
 */
public final class RunwayInputs {

    private RunwayInputs() {
    }

    public static DailyDeduction deduction(ForecastView v) {
        if (v.dailyAverageScope() == ForecastView.DailyAverageScope.TOTAL_EXPENSE) {
            return new DailyDeduction.TotalExpense(v.dailyAverage());
        }
        return new DailyDeduction.VariableOnly(v.dailyAverage(), v.fixedSchedule().stream()
                .map(i -> new DailyDeduction.FixedCharge(i.name(), i.amount(), i.billingDay()))
                .toList());
    }

    public static PaySchedule pay(RunwayProfile p) {
        return new PaySchedule(p.payCycle(), p.payAmount(), p.payday(), p.payAnchorDate(), p.workDays());
    }

    public static RunwayInput input(ForecastView v, RunwayProfile p) {
        return new RunwayInput(p.currentBalance(), p.balanceAsOf(), pay(p), deduction(v), v.longTermMonthlyExpense());
    }
}
