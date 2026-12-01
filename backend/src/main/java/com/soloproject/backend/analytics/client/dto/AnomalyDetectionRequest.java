package com.soloproject.backend.analytics.client.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * {@code POST /internal/v1/anomaly-detections} 요청 (API §7.4, Python {@code app/schemas/anomaly.py}).
 * 요청당 targets 200건, baseline 5,000건 이하({@link #MAX_TARGETS}, {@link #MAX_BASELINE}). 넘는 요청은 보내지 않는다.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AnomalyDetectionRequest(String requestId, LocalDate asOfDate, long ledgerVersion, List<Target> targets,
                                      List<BaselineItem> baseline) {

    public static final int MAX_TARGETS = 200;
    public static final int MAX_BASELINE = 5000;

    public AnomalyDetectionRequest {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(asOfDate, "asOfDate");
        targets = List.copyOf(targets);
        baseline = List.copyOf(baseline);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Target(long transactionId, long version, LocalDate transactedOn, String category, long amountKrw) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record BaselineItem(long transactionId, LocalDate transactedOn, String category, long amountKrw) {
    }
}
