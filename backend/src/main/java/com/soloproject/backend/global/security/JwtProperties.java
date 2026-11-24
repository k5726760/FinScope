package com.soloproject.backend.global.security;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * JWT 설정 (API §2.1). 비밀키는 환경 변수 {@code APP_JWT_SECRET}로만 받고 32바이트 이상이어야 한다.
 * 조건을 만족하지 않으면 애플리케이션이 시작되지 않는다.
 */
@ConfigurationProperties("app.jwt")
public record JwtProperties(String secret, Duration accessTokenTtl) {

    public static final int MIN_SECRET_BYTES = 32;

    public JwtProperties {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "APP_JWT_SECRET 환경 변수가 없거나 32바이트보다 짧습니다. 루트 .env 또는 환경 변수로 설정하세요.");
        }
        if (accessTokenTtl == null) {
            accessTokenTtl = Duration.ofMinutes(60);
        }
    }

    @Override
    public String toString() { // 비밀키를 로그에 남기지 않는다 (AGENTS §5)
        return "JwtProperties[secret=***, accessTokenTtl=" + accessTokenTtl + "]";
    }
}
