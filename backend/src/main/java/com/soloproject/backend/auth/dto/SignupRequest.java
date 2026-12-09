package com.soloproject.backend.auth.dto;

import com.soloproject.backend.global.validation.Utf8MaxBytes;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/auth/signup (API §2.4): email 형식·100자 이하.
 * <p>
 * password (2026-12-03 P6-7d 개선 WU-A 보완, 사용자 승인 계약 변경): 8자 이상 20자 이하, 영문 대소문자·숫자·공백을 뺀 출력 가능한 ASCII
 * 특수문자만(0x21~0x7E). 문자 조합(영문+숫자, 특수문자 포함, 대소문자 혼합)은 강제하지 않는다. 대소문자를 구분하며 값을 바꾸지 않는다
 * (trim·대소문자 변환·정규화 없음, BCrypt가 그대로 해시). UTF-8 72바이트 검사(BCrypt 입력 한도)는 내부 안전장치로 유지한다.
 * 이전 정책(8자 이상·글자 수 상한 없음·72바이트 이하·문자 제한 없음)으로 가입한 사용자의 로그인에는 영향이 없다(로그인 검증은 필수만).
 */
@Schema(description = "회원가입 요청")
public record SignupRequest(
        @NotBlank(message = "must not be blank")
        @Email(message = "must be a well-formed email address")
        @Size(max = 100, message = "must be at most 100 characters")
        @Schema(example = "demo@example.com", maxLength = 100) String email,

        @NotNull(message = "must not be null")
        @Size(min = PASSWORD_MIN_LENGTH, message = "must be at least 8 characters")
        @Size(max = PASSWORD_MAX_LENGTH, message = "must be at most 20 characters")
        @Pattern(regexp = PASSWORD_ALLOWED_CHARS, message = "must contain only ASCII letters, digits and symbols without spaces")
        @Utf8MaxBytes(72)
        @Schema(description = "영문(대소문자 구분)·숫자·특수문자(공백 제외 출력 가능한 ASCII)로 8~20자. 문자 조합은 강제하지 않는다 (예시 값은 문서용)",
                example = "Passw0rd!demo", format = "password", minLength = PASSWORD_MIN_LENGTH, maxLength = PASSWORD_MAX_LENGTH,
                pattern = PASSWORD_ALLOWED_CHARS)
        String password) {

    /** 회원가입 비밀번호 최소 글자 수 */
    public static final int PASSWORD_MIN_LENGTH = 8;
    /** 회원가입 비밀번호 최대 글자 수 */
    public static final int PASSWORD_MAX_LENGTH = 20;
    /** 허용 문자: '!'(0x21) ~ '~'(0x7E). 영문 대소문자·숫자·특수문자, 공백·제어 문자·비 ASCII 제외 */
    public static final String PASSWORD_ALLOWED_CHARS = "[!-~]*";

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "SignupRequest[email=" + email + ", password=***]";
    }
}
