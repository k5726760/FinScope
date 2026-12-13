package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * GET /api/v1/service-status 응답 (API §9.4, SPEC §10.7, PX X9 E5). {@code message}·{@code expectedEndAt}은 {@code ON}일 때만 값이 있고
 * {@code OFF}·{@code UNKNOWN}이면 null. {@code checkedAt}은 마지막 정상 조회 시각(없으면 null). 관리자 식별 정보·장애 상세는 주지 않는다.
 */
@Schema(description = "서비스 상태")
public record ServiceStatusView(
        @Schema(description = "ON·OFF·UNKNOWN(상태 조회 실패, OFF가 아님)", example = "OFF") String mode,
        @Schema(nullable = true) String message,
        @Schema(nullable = true) OffsetDateTime expectedEndAt,
        @Schema(nullable = true, description = "마지막 정상 조회 시각") OffsetDateTime checkedAt) {
}
