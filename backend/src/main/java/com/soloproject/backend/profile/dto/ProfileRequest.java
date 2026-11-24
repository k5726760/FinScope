package com.soloproject.backend.profile.dto;

import java.time.LocalDate;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * PUT /api/v1/me/financial-profile (API §3). 전체 교체.
 * 금액 범위는 API §1.2: currentBalance·payAmount·targetSavings 0 ~ 999,999,999,999.
 * 주기별 필드 조합(payday / payAnchorDate)과 balanceAsOf 미래 금지는 서비스에서 검사한다.
 */
public record ProfileRequest(
        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        Long currentBalance,

        @NotNull(message = "must not be null")
        LocalDate balanceAsOf,

        @NotNull(message = "must not be null")
        @Pattern(regexp = "MONTHLY|BIWEEKLY", message = "must be MONTHLY or BIWEEKLY")
        String payCycle,

        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        Long payAmount,

        @Min(value = 1, message = "must be between 1 and 28") @Max(value = 28, message = "must be between 1 and 28")
        Integer payday,

        LocalDate payAnchorDate,

        @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        Long targetSavings) {
}
