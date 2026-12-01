package com.soloproject.backend.analysis.anomaly;

import java.util.Map;

import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;

/**
 * ANOMALY call 결과 (메모리에만 둔다). 모든 분할 요청이 성공해야 만들어진다 (P5 5-5).
 *
 * @param analyticsVersion 마지막 응답의 규칙 버전 (요청이 없으면 null)
 * @param byId             Analytics가 판정한 대상의 결과 (BASELINE_TOO_LARGE 대상은 없다)
 */
public record AnomalyResults(String analyticsVersion, Map<Long, AnomalyDetectionResponse.Result> byId, int calls,
                             long httpMillis) {

    public AnomalyResults {
        byId = Map.copyOf(byId);
    }
}
