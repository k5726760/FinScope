package com.soloproject.backend.account.password;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/**
 * POST /api/v1/me/password-verification (API §10.6, SPEC §11.4). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * {@code currentPassword}의 입력 계약은 비밀번호 변경·회원 탈퇴와 같다({@code @NotNull}만, trim·정규화 없음). 사용자 id는 받지 않는다.
 */
@Schema(description = "현재 비밀번호 확인 요청")
public record PasswordVerificationRequest(
        @NotNull(message = "must not be null")
        @Schema(description = "현재 비밀번호", example = "Passw0rd!demo", format = "password")
        String currentPassword) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "PasswordVerificationRequest[currentPassword=***]";
    }
}
