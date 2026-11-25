package com.soloproject.backend.profile.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;
/** GET/PUT /api/v1/me/financial-profile 응답 (API §3). monthlyIncome·staleBalance는 계산값. */
@Schema(description = "재무 프로필 응답 (버전은 ETag 헤더)")
public record ProfileResponse(
        long currentBalance,
        LocalDate balanceAsOf,
        String payCycle,
        long payAmount,
        Integer payday,
        LocalDate payAnchorDate,
        long targetSavings,
        @Schema(description = "환산 월급(계산값): MONTHLY=payAmount, BIWEEKLY=payAmount×26÷12 버림", example = "5828333") long monthlyIncome,
        @Schema(description = "balanceAsOf가 오늘(KST)보다 35일 넘게 지났으면 true") boolean staleBalance,
        OffsetDateTime updatedAt) {
}
