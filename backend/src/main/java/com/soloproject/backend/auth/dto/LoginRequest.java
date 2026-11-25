package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** POST /api/v1/auth/login (API §2.4) */
@Schema(description = "로그인 요청")
public record LoginRequest(
        @NotBlank(message = "must not be blank") @Schema(example = "demo@example.com") String email,
        @NotNull(message = "must not be null") @Schema(example = "Passw0rd!demo", format = "password") String password) {

    @Override
    public String toString() { // 비밀번호를 로그에 남기지 않는다 (AGENTS §5)
        return "LoginRequest[email=" + email + ", password=***]";
    }
}
