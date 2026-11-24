package com.soloproject.backend.profile.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** GET/PUT /api/v1/me/financial-profile 응답 (API §3). monthlyIncome·staleBalance는 계산값. */
public record ProfileResponse(
        long currentBalance,
        LocalDate balanceAsOf,
        String payCycle,
        long payAmount,
        Integer payday,
        LocalDate payAnchorDate,
        long targetSavings,
        long monthlyIncome,
        boolean staleBalance,
        OffsetDateTime updatedAt) {
}
