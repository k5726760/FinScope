package com.soloproject.backend.profile.dto;

import java.time.LocalDate;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * PUT /api/v1/me/financial-profile (API §3). 전체 교체.
 * 금액 범위는 API §1.2: currentBalance·payAmount·targetSavings 0 ~ 999,999,999,999.
 * 주기별 필드 조합(payday / payAnchorDate)과 balanceAsOf 미래 금지는 서비스에서 검사한다.
 */
@Schema(description = "재무 프로필 (전체 교체). MONTHLY면 payday 필수·payAnchorDate null, BIWEEKLY면 반대")
public record ProfileRequest(
        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @Schema(description = "현금성 자산(원)", example = "5000000") Long currentBalance,

        @NotNull(message = "must not be null")
        @Schema(description = "잔액 기준일 = 분석 기준일. 오늘(KST) 이하", example = "2019-10-01") LocalDate balanceAsOf,

        @NotNull(message = "must not be null")
        @Pattern(regexp = "MONTHLY|BIWEEKLY", message = "must be MONTHLY or BIWEEKLY")
        @Schema(allowableValues = {"MONTHLY", "BIWEEKLY"}, example = "BIWEEKLY") String payCycle,

        @NotNull(message = "must not be null") @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @Schema(description = "회당 세후 급여(원)", example = "2690000") Long payAmount,

        @Min(value = 1, message = "must be between 1 and 28") @Max(value = 28, message = "must be between 1 and 28")
        @Schema(description = "MONTHLY만 1~28, BIWEEKLY면 null", nullable = true) Integer payday,

        @Schema(description = "BIWEEKLY만: 실제 지급일 하나(이후 14일 간격), MONTHLY면 null", example = "2019-09-27", nullable = true)
        LocalDate payAnchorDate,

        @Min(value = 0, message = "must be greater than or equal to 0")
        @Max(value = 999_999_999_999L, message = "must be less than or equal to 999999999999")
        @Schema(description = "목표 저축액(원), 생략 시 0", example = "0") Long targetSavings) {
}
