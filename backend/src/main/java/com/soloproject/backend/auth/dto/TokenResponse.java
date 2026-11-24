package com.soloproject.backend.auth.dto;

/** 로그인 응답 (API §2.4) */
public record TokenResponse(String accessToken, String tokenType, long expiresIn) {

    public static TokenResponse bearer(String accessToken, long expiresIn) {
        return new TokenResponse(accessToken, "Bearer", expiresIn);
    }

    @Override
    public String toString() { // 토큰을 로그에 남기지 않는다 (AGENTS §5)
        return "TokenResponse[accessToken=***, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}
