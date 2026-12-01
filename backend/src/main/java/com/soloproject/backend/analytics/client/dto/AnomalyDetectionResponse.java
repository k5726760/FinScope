package com.soloproject.backend.analytics.client.dto;

import java.math.BigDecimal;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * 이상 판정 응답 (API §7.4). 소수 값은 응답의 10진수 문자열을 그대로 {@link BigDecimal}로 바꾼 것이다
 * (부동소수점을 거치지 않음, 자릿수 유지). 이상이 아닌 거래의 점수(음수 포함)도 그대로 담는다 (P5 Q13).
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AnomalyDetectionResponse(String analyticsVersion, long ledgerVersion, List<Result> results) {

    public AnomalyDetectionResponse {
        results = List.copyOf(results);
    }

    /**
     * @param anomalyReason Z_SCORE(이상 지출) | INSUFFICIENT_SAMPLES | ZERO_VARIANCE | null(판정했으나 이상 아님)
     * @param anomalyScore  소수 셋째 자리. 판정 불가(INSUFFICIENT_SAMPLES·ZERO_VARIANCE)면 null
     * @param sampleMean    소수 둘째 자리. 표본 부족이면 null
     * @param sampleStd     소수 둘째 자리. 표본 부족이면 null
     */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Result(long transactionId, long version, boolean isAnomaly, String anomalyReason,
                         BigDecimal anomalyScore, int sampleSize, BigDecimal sampleMean, BigDecimal sampleStd) {
    }
}
