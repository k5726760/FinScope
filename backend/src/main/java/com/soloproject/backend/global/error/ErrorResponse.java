package com.soloproject.backend.global.error;

import java.time.OffsetDateTime;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 공통 오류 응답 (AGENTS §7, API §1.5).
 * {@code errors}는 입력 검증 실패일 때만 포함한다. {@code traceId}는 {@code X-Request-Id}와 같다.
 */
@Schema(description = "공통 오류 응답 (AGENTS §7). errors는 입력 검증 실패일 때만 있다")
public record ErrorResponse(
        @Schema(description = "SPEC §6 오류 코드", example = "INVALID_REQUEST") String code,
        String message,
        OffsetDateTime timestamp,
        @Schema(description = "응답 헤더 X-Request-Id와 같은 값") String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldErrorDetail> errors) {

    /** 필드 이름은 요청 필드 이름(camelCase) */
    public record FieldErrorDetail(String field, String reason) {
    }
}
