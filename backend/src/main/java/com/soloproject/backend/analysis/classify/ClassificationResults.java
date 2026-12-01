package com.soloproject.backend.analysis.classify;

import java.util.Map;

import com.soloproject.backend.analytics.client.dto.ClassificationResponse;

/**
 * CLASSIFY call 결과: 모든 분할 요청이 성공했을 때만 만들어진다 (부분 결과는 없다).
 *
 * @param byId 대상 거래 id → 결과 (사용자 확정 대상은 없음)
 */
public record ClassificationResults(String analyticsVersion, Map<Long, ClassificationResponse.Result> byId, int calls,
                                    long httpMillis) {

    public ClassificationResults {
        byId = Map.copyOf(byId);
    }
}
