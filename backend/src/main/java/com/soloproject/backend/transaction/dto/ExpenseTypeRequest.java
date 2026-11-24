package com.soloproject.backend.transaction.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** PATCH /api/v1/me/transactions/{id}/expense-type (API §4.4) */
public record ExpenseTypeRequest(
        @NotNull(message = "must not be null") @Pattern(regexp = "FIXED|VARIABLE", message = "must be FIXED or VARIABLE")
        String expenseType,
        Boolean applyToSimilar) {
}
