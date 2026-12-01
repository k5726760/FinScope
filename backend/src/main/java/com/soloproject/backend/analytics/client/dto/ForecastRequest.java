package com.soloproject.backend.analytics.client.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * {@code POST /internal/v1/forecasts} 요청 (API §7.3, Python {@code app/schemas/forecast.py}).
 * 관측 일수·기준 기간 달력 일수는 Core가 계산해 보낸다(P4 결정 C3). {@code billing_day}는 값이 없어도 null로 보낸다.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ForecastRequest(String requestId, LocalDate asOfDate, long ledgerVersion, long analysisVersion,
                              long profileVersion, LocalDate basisStart, LocalDate basisEnd, int observedDays,
                              int basisCalendarDays, List<Transaction> transactions) {

    public ForecastRequest {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(asOfDate, "asOfDate");
        Objects.requireNonNull(basisStart, "basisStart");
        Objects.requireNonNull(basisEnd, "basisEnd");
        transactions = List.copyOf(transactions);
    }

    /** @param expenseType FIXED | VARIABLE | UNCLASSIFIED */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Transaction(long transactionId, LocalDate transactedOn, String normalizedDescription,
                              String description, long amountKrw, String expenseType, Integer billingDay,
                              boolean isAnomaly) {
    }
}
