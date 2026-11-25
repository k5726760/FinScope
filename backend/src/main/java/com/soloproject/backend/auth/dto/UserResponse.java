package com.soloproject.backend.auth.dto;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import io.swagger.v3.oas.annotations.media.Schema;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.user.User;

/** 회원가입·내 정보 응답 (API §2.4). 일시는 KST 오프셋, 초 단위. */
@Schema(description = "사용자 정보 (비밀번호 해시는 나가지 않음)")
public record UserResponse(
        @Schema(example = "1") Long userId,
        @Schema(example = "demo@example.com") String email,
        @Schema(description = "가입 일시, KST 오프셋·초 단위", example = "2026-11-24T15:31:00+09:00") OffsetDateTime createdAt) {

    public static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getEmail(),
                user.getCreatedAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime());
    }
}
