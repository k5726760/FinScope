package com.soloproject.backend.runway;

import com.soloproject.backend.forecast.dto.ForecastQualityView;
import com.soloproject.backend.runway.domain.RunwayResult;
import com.soloproject.backend.runway.dto.RunwayResponseView;
import com.soloproject.backend.runway.dto.RunwayResultView;

/** 계산기 결과 → 공개 응답 (API §5.2). 계산기가 이미 표시값으로 바꾼 잔액을 다시 반올림하지 않는다. */
public final class RunwayResponses {

    private RunwayResponses() {
    }

    static RunwayResponseView of(RunwayResult r, ForecastQualityView forecast, boolean staleBalance) {
        RunwayResultView v = result(r);
        return new RunwayResponseView(v.status(), v.monthlyIncome(), v.longTermMonthlyExpense(), v.netCashflow(),
                v.startDate(), v.depletionDate(), v.depletionMonth(), v.depletesBeyondHorizon(), v.shortageDate(),
                v.minBalance(), v.recoveryDate(), v.runwayDays(), v.runwayMonths(), v.monthlyBalances(), forecast,
                staleBalance);
    }

    /** 계산 결과 필드만 (소득 시뮬레이션의 newRunway, 2026-12-03 WU-C). {@link #of}와 같은 변환을 쓴다 */
    public static RunwayResultView result(RunwayResult r) {
        return new RunwayResultView(r.status().name(), r.monthlyIncome(), r.longTermMonthlyExpense(), r.netCashflow(),
                r.startDate(), r.depletionDate(), r.depletionMonth() == null ? null : r.depletionMonth().toString(),
                r.depletesBeyondHorizon(), r.shortageDate(), r.minBalance(), r.recoveryDate(), r.runwayDays(),
                r.runwayMonths() == null ? null : r.runwayMonths().toPlainString(),
                r.monthlyBalances().stream()
                        .map(m -> new RunwayResponseView.MonthlyBalanceView(m.month().toString(), m.endBalance()))
                        .toList());
    }
}
