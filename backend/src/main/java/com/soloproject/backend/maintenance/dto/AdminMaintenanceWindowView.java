package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** 관리자 점검 안내 (API §9.4). 버전은 단건 응답의 ETag 헤더와 목록 항목의 {@code version} */
@Schema(description = "관리자 점검 안내")
public record AdminMaintenanceWindowView(long id, String title, String body, OffsetDateTime scheduledStartAt,
                                         OffsetDateTime scheduledEndAt,
                                         @Schema(description = "SCHEDULED·CANCELLED", example = "SCHEDULED") String status,
                                         @Schema(nullable = true) Long createdBy, @Schema(nullable = true) Long updatedBy,
                                         OffsetDateTime createdAt, OffsetDateTime updatedAt, long version) {
}
