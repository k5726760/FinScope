package com.soloproject.backend.analytics.client.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * {@code POST /internal/v1/classifications} 요청 (API §7.2, Python {@code app/schemas/classification.py}).
 * 내부 DTO라 snake_case로만 직렬화한다(AGENTS §1.3). 외부 DTO와 섞어 쓰지 않는다.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ClassificationRequest(String requestId, LocalDate asOfDate, long ledgerVersion, List<Target> targets,
                                    List<HistoryItem> history) {

    public ClassificationRequest {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(asOfDate, "asOfDate");
        targets = List.copyOf(targets);
        history = List.copyOf(history);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Target(long transactionId, long version, LocalDate transactedOn, String normalizedDescription,
                         String category, long amountKrw, boolean isUserOverridden) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HistoryItem(long transactionId, LocalDate transactedOn, String normalizedDescription,
                              String category, long amountKrw) {
    }
}
