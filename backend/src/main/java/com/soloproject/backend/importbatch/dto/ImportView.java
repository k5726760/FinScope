package com.soloproject.backend.importbatch.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.media.Schema;

/** API §4.2 처리 상태 응답 */
@Schema(name = "ImportView", description = "CSV 업로드 처리 상태 (API §4.2)")
public record ImportView(
        long importId,
        @Schema(allowableValues = {"KAGGLE_SAMPLE", "DOMESTIC_CARD"}) String sourceType,
        String originalFilename,
        @Schema(allowableValues = {"PENDING", "PROCESSING", "COMPLETED", "FAILED"}) String status,
        @Schema(description = "10진수 문자열(끝자리 0 제거). 원화 파일이면 null", example = "1345", nullable = true) String exchangeRate,
        @Schema(nullable = true) Integer totalRows,
        int insertedCount,
        int skippedDuplicateCount,
        int failedCount,
        @Schema(description = "최대 100건. row는 헤더를 뺀 CSV 레코드 순번(1부터)") List<FailedRow> failedRows,
        @Schema(nullable = true) LocalDate periodStart,
        @Schema(nullable = true) LocalDate periodEnd,
        @Schema(description = "최대 100건. REFUND_UNMATCHED {type,row,reason}, POSSIBLE_MANUAL_DUPLICATE {type,row,transactionId}")
        List<Map<String, Object>> warnings,
        @Schema(description = "생략된 경고를 포함한 전체 경고 수 (warnings는 앞의 100건만). 경고가 없으면 0", example = "0")
        int warningCount,
        @Schema(description = "배치 전체 실패 사유 (NO_DATA_ROWS, FAILURE_RATE_EXCEEDED, MAX_ATTEMPTS_EXCEEDED 등)", nullable = true)
        String errorMessage,
        OffsetDateTime createdAt,
        @Schema(nullable = true) OffsetDateTime completedAt) {

    public record FailedRow(int row, String reason) {
    }
}
