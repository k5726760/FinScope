package com.soloproject.backend.analysis.forecast;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;

/**
 * FORECAST call 결과 (메모리에만 둔다).
 *
 * @param response              검증을 통과한 Analytics 응답 (HTTP를 보내지 않았거나 422면 null)
 * @param analyticsInsufficient Analytics가 422 INSUFFICIENT_TRANSACTION_DATA로 답했다(Core 판정과 불일치, 업무상 Skipped)
 */
public record ForecastResults(ForecastResponse response, boolean analyticsInsufficient, long httpMillis) {

    static ForecastResults none() {
        return new ForecastResults(null, false, 0);
    }
}
