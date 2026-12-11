package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/auth/email-verification/confirm (API §9.2, PX X5). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * {@code token}: null·빈 값·공백만·256자 초과만 {@code 400 INVALID_REQUEST}(필드 {@code token}). 그 밖의 쓸 수 없는 값은 모두
 * {@code 400 INVALID_TOKEN}이며 원인(형식 불일치·위조·만료·사용·폐기·목적 불일치)을 구분하지 않는다(X4와 같은 정책, 2026-12-11 결정 2).
 * trim·정규화하지 않는다. 사용자 ID는 받지 않는다(대상은 토큰으로만 정한다).
 */
@Schema(description = "이메일 인증 확인")
public record EmailVerificationConfirmRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = TOKEN_MAX_LENGTH, message = "must be at most 256 characters")
        @Schema(description = "인증 메일 링크의 URL 프래그먼트 #token= 뒤 값 (예시 값은 문서용)",
                example = "q1W2e3R4t5Y6u7I8o9P0a1S2d3F4g5H6j7K8l9Z0x1C", maxLength = TOKEN_MAX_LENGTH)
        String token) {

    /** 토큰 입력 길이 상한 (X4와 같은 값). 발급 토큰은 43자다 */
    public static final int TOKEN_MAX_LENGTH = 256;

    @Override
    public String toString() { // 토큰을 로그에 남기지 않는다 (AGENTS §5)
        return "EmailVerificationConfirmRequest[token=***]";
    }
}
