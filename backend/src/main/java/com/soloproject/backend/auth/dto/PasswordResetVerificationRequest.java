package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/auth/password-reset/verification (API §9.2). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * {@code token}의 형식 규칙은 {@link PasswordResetConfirmRequest}와 같다: null·빈 값·공백만·256자 초과만 {@code 400 INVALID_REQUEST}이고
 * 그 밖의 쓸 수 없는 값은 모두 {@code 400 INVALID_TOKEN}이다(원인 구분 없음). trim·정규화하지 않는다.
 */
@Schema(description = "비밀번호 재설정 링크 확인")
public record PasswordResetVerificationRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = PasswordResetConfirmRequest.TOKEN_MAX_LENGTH, message = "must be at most 256 characters")
        @Schema(description = "재설정 메일 링크의 URL 프래그먼트 #token= 뒤 값 (예시 값은 문서용)",
                example = "q1W2e3R4t5Y6u7I8o9P0a1S2d3F4g5H6j7K8l9Z0x1C", maxLength = PasswordResetConfirmRequest.TOKEN_MAX_LENGTH)
        String token) {

    @Override
    public String toString() { // 토큰을 로그에 남기지 않는다 (AGENTS §5)
        return "PasswordResetVerificationRequest[token=***]";
    }
}
