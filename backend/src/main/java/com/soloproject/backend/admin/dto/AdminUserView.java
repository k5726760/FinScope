package com.soloproject.backend.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** 권한 부여 전 대상 회원 확인 (API §9.3). 대상을 확인하는 데 필요한 네 값만 준다(닉네임·가입일·사진·금융 정보 없음). */
@Schema(description = "권한 부여 전 확인하는 회원 정보")
public record AdminUserView(
        @Schema(example = "42") long userId,
        @Schema(example = "user@example.com") String email,
        @Schema(allowableValues = {"ROLE_ADMIN", "ROLE_USER"}, example = "ROLE_USER") String role,
        @Schema(description = "이메일 인증 완료 여부", example = "true") boolean emailVerified) {
}
