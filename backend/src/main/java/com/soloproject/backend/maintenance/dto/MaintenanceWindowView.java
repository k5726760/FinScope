package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** 공개 점검 안내 항목 (API §9.4). 관리자 식별 정보·상태·버전은 주지 않는다 */
@Schema(description = "점검 안내")
public record MaintenanceWindowView(long id, String title, String body, OffsetDateTime scheduledStartAt, OffsetDateTime scheduledEndAt) {
}
