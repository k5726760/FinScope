package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET·PUT /api/v1/admin/service-mode 응답 (API §9.4). 버전은 ETag 헤더로 준다 */
@Schema(description = "관리자 점검 모드")
public record ServiceModeView(boolean enabled, @Schema(nullable = true) String message,
                              @Schema(nullable = true) OffsetDateTime expectedEndAt, OffsetDateTime updatedAt) {
}
