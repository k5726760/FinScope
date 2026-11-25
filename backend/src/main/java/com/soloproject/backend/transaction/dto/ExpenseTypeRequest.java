package com.soloproject.backend.transaction.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** PATCH /api/v1/me/transactions/{id}/expense-type (API §4.4) */
@Schema(description = "분류 확정")
public record ExpenseTypeRequest(
        @NotNull(message = "must not be null") @Pattern(regexp = "FIXED|VARIABLE", message = "must be FIXED or VARIABLE")
        @Schema(allowableValues = {"FIXED", "VARIABLE"}, example = "FIXED") String expenseType,
        @Schema(description = "true면 같은 정규화 가맹점의 내 다른 지출에도 적용 (기본 false)", example = "true") Boolean applyToSimilar) {
}
