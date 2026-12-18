package com.soloproject.backend.spending.dto;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** 이상 지출 목록 (API §5.7, SPEC §3.G). 커서 페이지네이션은 거래 목록과 같은 규칙(정렬 거래일·id 내림차순) */
@Schema(name = "SpendingAnomalyPage")
public record SpendingAnomalyPage(
        String period, LocalDate from, LocalDate to,
        List<Item> items,
        @Schema(description = "다음 페이지 커서(불투명 base64url). 마지막 페이지면 null", nullable = true) String nextCursor,
        boolean hasNext,
        boolean analysisPending,
        @Schema(allowableValues = {"OK", "UNRESOLVED"}) String analysisIntegrity) {

    /**
     * @param baselineStatus  AVAILABLE이 아니면 baselineAverage·excessAmount·baselineSize가 null이다(0으로 바꾸지 않는다)
     * @param baselineAverage 같은 카테고리 최근 12개월 평소 지출 평균 (10진수 문자열, 소수 2자리)
     * @param excessAmount    금액 − 평균, 원 단위 0 방향 버림
     */
    @Schema(name = "SpendingAnomalyItem")
    public record Item(long transactionId, LocalDate transactedOn, String description, String category,
                       @Schema(nullable = true) String displayName, long amount,
                       @Schema(allowableValues = {"AVAILABLE", "ANALYSIS_PENDING", "ANALYSIS_UNRESOLVED",
                               "INSUFFICIENT_BASELINE", "BASELINE_CHANGED"}) String baselineStatus,
                       @Schema(nullable = true, example = "30000.00") String baselineAverage,
                       @Schema(nullable = true) Long excessAmount,
                       @Schema(nullable = true) Integer baselineSize) {
    }
}
