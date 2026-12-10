package com.soloproject.backend.auth.dto;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.user.User;

/**
 * 회원가입·내 정보 응답 (API §2.4). 일시는 KST 오프셋, 초 단위.
 * <p>
 * PX X1 (API §2.4 {@code GET /api/v1/me}·§9.2): 내 정보에만 role·emailVerified를 추가한다(추가형). 회원가입 응답은 API §9.2에 따라
 * "그대로"이므로 두 필드를 null로 두고 직렬화하지 않는다. 이메일 인증 상태는 X1에서 읽기만 한다.
 */
@Schema(description = "사용자 정보 (비밀번호 해시는 나가지 않음)")
public record UserResponse(
        @Schema(example = "1") Long userId,
        @Schema(example = "demo@example.com") String email,
        @Schema(description = "가입 일시, KST 오프셋·초 단위", example = "2026-11-24T15:31:00+09:00") OffsetDateTime createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "현재 역할 (내 정보에만, PX X1)", allowableValues = {"ROLE_USER", "ROLE_ADMIN"}, example = "ROLE_USER")
        String role,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "이메일 인증 완료 여부 (내 정보에만, PX X1)", example = "false")
        Boolean emailVerified) {

    /** 회원가입 응답: 기존 세 필드만 (API §9.2 "그대로") */
    public static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getEmail(), createdAt(user), null, null);
    }

    /** 내 정보 응답: 기존 세 필드 + 현재 DB의 role·emailVerified(email_verified_at IS NOT NULL) */
    public static UserResponse withAuthState(User user) {
        return new UserResponse(user.getId(), user.getEmail(), createdAt(user), user.getRole(),
                user.getEmailVerifiedAt() != null);
    }

    private static OffsetDateTime createdAt(User user) {
        return user.getCreatedAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }
}
