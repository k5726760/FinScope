package com.soloproject.backend.admin.dto;

import java.util.Map;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * GET /api/v1/admin/ops/summary (API §9.3, SPEC §10.5 S3). 집계 5종만: 사용자별 금액·이메일·거래 정보는 없다. 상태별 건수는 0건도 키를 준다.
 */
@Schema(description = "운영 요약")
public record OpsSummary(
        @Schema(description = "전체 사용자 수") long userCount,
        @Schema(description = "Outbox 상태별 건수 (PENDING·PROCESSING·PUBLISHED·DEAD)") Map<String, Long> outboxStatusCounts,
        @Schema(description = "Outbox DEAD 건수") long deadCount,
        @Schema(description = "CSV 업로드 상태별 건수 (PENDING·PROCESSING·COMPLETED·FAILED)") Map<String, Long> importStatusCounts,
        @Schema(description = "현재 점검 상태. X9 전에는 항상 OFF", allowableValues = {"ON", "OFF", "UNKNOWN"}) String serviceMode) {
}
