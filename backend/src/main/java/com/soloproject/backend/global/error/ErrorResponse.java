package com.soloproject.backend.global.error;

import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 공통 오류 응답 (AGENTS §7, API §1.5).
 * {@code errors}는 입력 검증 실패일 때만 포함한다. {@code traceId}는 {@code X-Request-Id}와 같다.
 */
public record ErrorResponse(
        String code,
        String message,
        OffsetDateTime timestamp,
        String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldErrorDetail> errors) {

    /** 필드 이름은 요청 필드 이름(camelCase) */
    public record FieldErrorDetail(String field, String reason) {
    }
}
