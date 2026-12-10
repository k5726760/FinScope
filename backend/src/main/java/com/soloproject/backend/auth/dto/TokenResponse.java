package com.soloproject.backend.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
/** 로그인 응답 (API §2.4) */
@Schema(description = "로그인 응답. accessToken을 Authorization: Bearer 헤더(Swagger UI는 Authorize)에 넣는다")
public record TokenResponse(
        @Schema(description = "JWT HS256 Access 토큰 (sub·iat·exp·ver만 담김. ver는 서버의 인증 버전이며 역할·개인정보는 담지 않음)", example = "<로그인 응답의 토큰>") String accessToken,
        @Schema(example = "Bearer") String tokenType,
        @Schema(description = "유효 시간(초)", example = "3600") long expiresIn) {

    public static TokenResponse bearer(String accessToken, long expiresIn) {
        return new TokenResponse(accessToken, "Bearer", expiresIn);
    }

    @Override
    public String toString() { // 토큰을 로그에 남기지 않는다 (AGENTS §5)
        return "TokenResponse[accessToken=***, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}
