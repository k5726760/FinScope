package com.soloproject.backend.runway;

import com.soloproject.backend.forecast.dto.ForecastQualityView;
import com.soloproject.backend.runway.domain.RunwayResult;
import com.soloproject.backend.runway.dto.RunwayResponseView;
import com.soloproject.backend.runway.dto.RunwayResultView;

/** 계산기 결과 → 공개 응답 (API §5.2). 계산기가 이미 표시값으로 바꾼 잔액을 다시 반올림하지 않는다. */
public final class RunwayResponses {

    private RunwayResponses() {
    }

    /** 런웨이 소득 근거: 확정 소득만 (PX X12 R23) */
    public static final String INCOME_BASIS_CONFIRMED = "CONFIRMED";

    /**
     * @param expectedMonthlyIncome IRREGULAR 예상 월 소득 (없으면 null). 계산 결과에는 영향이 없고 참고값만 만든다 (PX X12)
     */
    static RunwayResponseView of(RunwayResult r, ForecastQualityView forecast, boolean staleBalance,
                                 Long expectedMonthlyIncome) {
        RunwayResultView v = result(r);
        return new RunwayResponseView(v.status(), v.monthlyIncome(), v.longTermMonthlyExpense(), v.netCashflow(),
                v.startDate(), v.depletionDate(), v.depletionMonth(), v.depletesBeyondHorizon(), v.shortageDate(),
                v.minBalance(), v.recoveryDate(), v.runwayDays(), v.runwayMonths(), v.monthlyBalances(), forecast,
                staleBalance, INCOME_BASIS_CONFIRMED, expectedMonthlyIncome,
                expectedNetCashflow(expectedMonthlyIncome, r.longTermMonthlyExpense()));
    }

    /** 예상 순현금흐름 = 예상 월 소득 − 장기 월 지출 (예상 소득이 없으면 null, PX X12 R23). 두 값 모두 안전 정수 범위라 넘치지 않는다 */
    public static Long expectedNetCashflow(Long expectedMonthlyIncome, long longTermMonthlyExpense) {
        return expectedMonthlyIncome == null ? null : Math.subtractExact(expectedMonthlyIncome, longTermMonthlyExpense);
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
