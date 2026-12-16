package com.soloproject.backend.auth.dto;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.user.User;

/**
 * 내 정보 응답 (API §2.4 {@code GET /api/v1/me}·§10.1 {@code PATCH /api/v1/me}).
 * <ul>
 *   <li>기존 필드 {@code userId}·{@code email}·{@code createdAt}·{@code role}·{@code emailVerified}는 그대로다(PX X1).</li>
 *   <li>PY Y1: {@code nickname}(문자열 또는 {@code null}, 미등록이면 {@code null}로 항상 포함)을 추가했다. 프로필 버전은 본문이 아니라
 *       {@code ETag} 헤더로 준다({@link #profileVersion()}).</li>
 *   <li>PY Y2: {@code hasProfileImage}(사진 등록 여부)와 {@code profileImageUpdatedAt}(마지막 등록·변경 시각, KST 초 단위, 미등록이면 {@code null},
 *       항상 포함)을 추가했다. 저장 키·경로는 내보내지 않는다.</li>
 * </ul>
 * 회원가입 응답({@link UserResponse}, 기존 세 필드)은 바꾸지 않는다.
 */
@Schema(description = "내 정보 (비밀번호 해시는 나가지 않음)")
public record MeResponse(
        @Schema(example = "1") Long userId,
        @Schema(example = "demo@example.com") String email,
        @Schema(description = "가입 일시, KST 오프셋·초 단위", example = "2026-11-24T15:31:00+09:00") OffsetDateTime createdAt,
        @Schema(description = "현재 역할 (PX X1)", allowableValues = {"ROLE_USER", "ROLE_ADMIN"}, example = "ROLE_USER") String role,
        @Schema(description = "이메일 인증 완료 여부 (PX X1)", example = "false") Boolean emailVerified,
        @JsonInclude(JsonInclude.Include.ALWAYS)
        @Schema(description = "표시용 닉네임. 미등록이면 null (PY Y1)", nullable = true, example = "핀플래너") String nickname,
        @Schema(description = "프로필 사진 등록 여부. false면 기본 아이콘 (PY Y2)", example = "false") boolean hasProfileImage,
        @JsonInclude(JsonInclude.Include.ALWAYS)
        @Schema(description = "프로필 사진 마지막 등록·변경 시각, KST 오프셋·초 단위. 미등록이면 null (PY Y2)", nullable = true,
                example = "2026-12-16T15:31:00+09:00") OffsetDateTime profileImageUpdatedAt,
        @JsonIgnore long profileVersion) {

    /** 현재 DB 값으로 만든다: role·emailVerified(email_verified_at IS NOT NULL)·nickname·사진 등록 여부·사진 시각·profile_version */
    public static MeResponse from(User user) {
        return new MeResponse(user.getId(), user.getEmail(), kst(user.getCreatedAt()),
                user.getRole(), user.getEmailVerifiedAt() != null, user.getNickname(),
                user.getProfileImageKey() != null, user.getProfileImageKey() == null ? null : kst(user.getProfileImageUpdatedAt()),
                user.getProfileVersion());
    }

    private static OffsetDateTime kst(java.time.Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }

    @Override
    public String toString() {   // 닉네임·이메일을 로그에 남기지 않는다 (AGENTS §5)
        return "MeResponse[userId=" + userId + ", profileVersion=" + profileVersion + "]";
    }
}
