package com.soloproject.backend.analytics.client.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * 내부 Analytics 공통 오류 형식 (API §7.1): {@code {code, message, timestamp, trace_id, errors}}.
 * {@code errors}는 항상 배열이며 비어 있을 수 있다(P4 결정 ⑥). Core 외부 오류 형식과 다른 클래스다.
 * {@code message}는 받아 두기만 하고 로그·외부 응답에 쓰지 않는다.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AnalyticsErrorResponse(String code, String message, String timestamp, String traceId,
                                     List<FieldError> errors) {

    public AnalyticsErrorResponse {
        errors = List.copyOf(errors);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record FieldError(String field, String reason) {
    }
}
