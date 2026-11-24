package com.soloproject.backend.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** POST /api/v1/auth/login (API §2.4) */
public record LoginRequest(
        @NotBlank(message = "must not be blank") String email,
        @NotNull(message = "must not be null") String password) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "LoginRequest[email=" + email + ", password=***]";
    }
}
