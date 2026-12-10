package com.soloproject.backend.auth.dto;

import com.soloproject.backend.global.validation.Utf8MaxBytes;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/auth/password-reset/confirm (API §9.2, PX X4). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * <ul>
 *   <li>{@code token}: null·빈 값·공백만·256자 초과만 {@code 400 INVALID_REQUEST}(필드 {@code token}). 그 밖의 쓸 수 없는 값은 모두
 *       {@code 400 INVALID_TOKEN}이며 원인(형식 불일치·위조·만료·사용·폐기·목적 불일치)을 구분하지 않는다(2026-12-10 사용자 확정).
 *       trim·정규화하지 않는다.</li>
 *   <li>{@code newPassword}: 회원가입·비밀번호 변경과 같은 규칙. 현재 비밀번호와 같아도 허용한다(X3 규칙을 적용하지 않음).</li>
 * </ul>
 * 사용자 ID·현재 비밀번호는 받지 않는다(대상은 토큰으로만 정한다).
 */
@Schema(description = "비밀번호 재설정 확인")
public record PasswordResetConfirmRequest(
        @NotBlank(message = "must not be blank")
        @Size(max = TOKEN_MAX_LENGTH, message = "must be at most 256 characters")
        @Schema(description = "재설정 메일 링크의 URL 프래그먼트 #token= 뒤 값 (예시 값은 문서용)",
                example = "q1W2e3R4t5Y6u7I8o9P0a1S2d3F4g5H6j7K8l9Z0x1C", maxLength = TOKEN_MAX_LENGTH)
        String token,

        @NotNull(message = "must not be null")
        @Size(min = SignupRequest.PASSWORD_MIN_LENGTH, message = "must be at least 8 characters")
        @Size(max = SignupRequest.PASSWORD_MAX_LENGTH, message = "must be at most 20 characters")
        @Pattern(regexp = SignupRequest.PASSWORD_ALLOWED_CHARS,
                message = "must contain only ASCII letters, digits and symbols without spaces")
        @Utf8MaxBytes(72)
        @Schema(description = "새 비밀번호. 회원가입과 같은 규칙: 영문(대소문자 구분)·숫자·특수문자(공백 제외 출력 가능한 ASCII)로 8~20자 "
                + "(예시 값은 문서용)",
                example = "N3w-Passw0rd!", format = "password", minLength = SignupRequest.PASSWORD_MIN_LENGTH,
                maxLength = SignupRequest.PASSWORD_MAX_LENGTH, pattern = SignupRequest.PASSWORD_ALLOWED_CHARS)
        String newPassword) {

    /** 토큰 입력 길이 상한 (2026-12-10 사용자 확정). 발급 토큰은 43자다 */
    public static final int TOKEN_MAX_LENGTH = 256;

    @Override
    public String toString() { // 토큰·비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "PasswordResetConfirmRequest[token=***, newPassword=***]";
    }
}
