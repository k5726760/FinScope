package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/auth/password-reset/request (API §9.2, PX X4). 엄격 DTO(알 수 없는 필드 거부, {@code WebConfig.STRICT_BODY_TYPES}).
 * <p>
 * {@code email}: 회원가입({@link SignupRequest})과 같은 입력 제약(2026-12-10 사용자 확정). 조회는 로그인과 같은 대소문자 무시 비교이며 값을
 * 바꾸지 않는다(trim·소문자 변환 없음). 형식 오류만 {@code 400}이고, 계정이 없어도 같은 {@code 202}다.
 */
@Schema(description = "비밀번호 재설정 요청")
public record PasswordResetRequest(
        @NotBlank(message = "must not be blank")
        @Email(message = "must be a well-formed email address")
        @Size(max = 100, message = "must be at most 100 characters")
        @Schema(description = "가입한 이메일. 가입 여부와 관계없이 같은 202 응답을 준다", example = "demo@example.com", maxLength = 100)
        String email) {

    @Override
    public String toString() { // 재설정 요청 이메일을 로그에 남기지 않는다 (계정 존재 비노출, AGENTS §5)
        return "PasswordResetRequest[email=***]";
    }
}
