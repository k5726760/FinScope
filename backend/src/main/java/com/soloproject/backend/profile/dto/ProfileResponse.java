package com.soloproject.backend.profile.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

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
        @Schema(description = "환산 월 소득(계산값, 원 단위 버림): MONTHLY=payAmount, BIWEEKLY=payAmount×26÷12, WEEKLY=payAmount×52÷12, "
                + "DAILY=payAmount×근무 요일 수×52÷12, NONE=0. 실제 달의 지급 횟수 합계와 다를 수 있다", example = "5828333") long monthlyIncome,
        @Schema(description = "balanceAsOf가 오늘(KST)보다 35일 넘게 지났으면 true") boolean staleBalance,
        OffsetDateTime updatedAt,
        @Schema(description = "DAILY 근무 요일(월→일 순서). 그 밖의 주기는 null", nullable = true) List<String> workDays) {
}
