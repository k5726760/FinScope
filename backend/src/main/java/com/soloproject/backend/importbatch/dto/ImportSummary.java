package com.soloproject.backend.importbatch.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** API §4.3 업로드 이력 항목: §4.2에서 failedRows, warnings를 뺀 요약 */
@Schema(name = "ImportSummary", description = "업로드 이력 항목 (API §4.3)")
public record ImportSummary(long importId, String sourceType, String originalFilename, String status,
                            @Schema(nullable = true) String exchangeRate, @Schema(nullable = true) Integer totalRows,
                            int insertedCount, int skippedDuplicateCount, int failedCount,
                            @Schema(description = "전체 경고 수 (§4.2와 같은 값)") int warningCount,
                            @Schema(nullable = true) LocalDate periodStart, @Schema(nullable = true) LocalDate periodEnd,
                            @Schema(nullable = true) String errorMessage, OffsetDateTime createdAt,
                            @Schema(nullable = true) OffsetDateTime completedAt) {
}
