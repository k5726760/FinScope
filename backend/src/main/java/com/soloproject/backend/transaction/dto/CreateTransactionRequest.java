package com.soloproject.backend.transaction.dto;

import java.time.LocalDate;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/me/transactions (API §4.4). 원화만 받는다. 금액 1 ~ 999,999,999,999 (API §1.2).
 * transactedOn ≤ 오늘(KST), category ∈ 표준 카테고리 는 서비스에서 검사한다.
 * 본문에 userId가 있어도 무시한다(알 수 없는 필드) — 사용자 ID는 인증 주체에서만 얻는다 (AGENTS §5).
 */
public record CreateTransactionRequest(
        @NotNull(message = "must not be null") LocalDate transactedOn,
        @NotBlank(message = "must not be blank") @Size(max = 200, message = "must be at most 200 characters")
        String description,
        @NotNull(message = "must not be null") @Min(value = 1, message = "must be greater than or equal to 1")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        Long amount,
        @NotNull(message = "must not be null") @Pattern(regexp = "INCOME|EXPENSE", message = "must be INCOME or EXPENSE")
        String txType,
        @NotNull(message = "must not be null") String category,
        @Size(max = 50, message = "must be at most 50 characters") String accountName) {
}
