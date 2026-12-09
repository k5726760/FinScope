package com.soloproject.backend.transaction.dto;

import java.time.LocalDate;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import com.soloproject.backend.global.money.JsonIntegerAmountDeserializer;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * POST /api/v1/me/transactions (API §4.4). 원화만 받는다. 금액 1 ~ 999,999,999,999 (API §1.2).
 * 금액은 JSON 정수 토큰만 받는다({@link JsonIntegerAmountDeserializer}, 2026-12-02 P6-7a 후속: 소수·문자열 금액 수용 결함 수정).
 * transactedOn ≤ 오늘(KST), category ∈ 표준 카테고리 는 서비스에서 검사한다.
 * 본문에 userId가 있어도 무시한다(알 수 없는 필드) — 사용자 ID는 인증 주체에서만 얻는다 (AGENTS §5).
 */
@Schema(description = "수동 거래 등록 (원화만)")
public record CreateTransactionRequest(
        @NotNull(message = "must not be null") @Schema(description = "오늘(KST) 이하", example = "2019-09-28") LocalDate transactedOn,
        @NotBlank(message = "must not be blank") @Size(max = 200, message = "must be at most 200 characters")
        @Schema(example = "전통시장 현금") String description,
        @NotNull(message = "must not be null") @Min(value = 1, message = "must be greater than or equal to 1")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @JsonDeserialize(using = JsonIntegerAmountDeserializer.class)
        @Schema(description = "원 단위 1 ~ 999,999,999,999", example = "23000") Long amount,
        @NotNull(message = "must not be null") @Pattern(regexp = "INCOME|EXPENSE", message = "must be INCOME or EXPENSE")
        @Schema(allowableValues = {"INCOME", "EXPENSE"}, example = "EXPENSE") String txType,
        @NotNull(message = "must not be null") @Schema(description = "GET /api/v1/categories 목록 안의 값", example = "Groceries") String category,
        @Size(max = 50, message = "must be at most 50 characters") @Schema(example = "Cash", nullable = true) String accountName) {
}
