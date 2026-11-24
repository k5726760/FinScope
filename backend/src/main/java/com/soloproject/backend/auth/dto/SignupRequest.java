package com.soloproject.backend.auth.dto;

import com.soloproject.backend.global.validation.Utf8MaxBytes;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** POST /api/v1/auth/signup (API §2.4): email 형식·100자 이하, password 8자 이상·UTF-8 72바이트 이하 */
public record SignupRequest(
        @NotBlank(message = "must not be blank")
        @Email(message = "must be a well-formed email address")
        @Size(max = 100, message = "must be at most 100 characters")
        String email,

        @NotNull(message = "must not be null")
        @Size(min = 8, message = "must be at least 8 characters")
        @Utf8MaxBytes(72)
        String password) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "SignupRequest[email=" + email + ", password=***]";
    }
}
