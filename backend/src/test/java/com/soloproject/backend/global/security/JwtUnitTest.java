package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;

/** 단위 테스트: Spring 컨텍스트 없이 JWT 발급·검증 규칙을 고정된 Clock으로 확인한다 (API §2.1). */
class JwtUnitTest {

    private static final String SECRET = "unit-test-only-secret-0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-11-24T06:31:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JwtProperties properties = new JwtProperties(SECRET, Duration.ofMinutes(60));
    private final JwtConfig config = new JwtConfig();

    private JwtTokenService service(Instant at) {
        return new JwtTokenService(config.jwtSigningKey(properties), properties, Clock.fixed(at, SEOUL));
    }

    private JwtDecoder decoder(Instant at) {
        return config.jwtDecoder(config.jwtSigningKey(properties), Clock.fixed(at, SEOUL));
    }

    @Test
    void issuesSixtyMinuteTokenWithUserIdSubject() {
        JwtTokenService.IssuedToken token = service(NOW).issue(42L, 0L);

        Jwt jwt = decoder(NOW.plusSeconds(10)).decode(token.value());

        assertThat(token.expiresInSeconds()).isEqualTo(3600);
        assertThat(jwt.getSubject()).isEqualTo("42");
        assertThat(jwt.getIssuedAt()).isEqualTo(NOW);
        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plusSeconds(3600));
        assertThat(jwt.getClaims()).containsOnlyKeys("sub", "iat", "exp", "ver");   // PX X1: ver 추가 (SPEC §10.1)
        assertThat(jwt.getClaims().get("ver")).isEqualTo(0L);
        assertThat(token.toString()).doesNotContain(token.value());
    }

    @Test
    void rejectsTokenAfterExpiryWithoutClockSkew() {
        String token = service(NOW).issue(42L, 0L).value();

        assertThat(decoder(NOW.plusSeconds(3599)).decode(token).getSubject()).isEqualTo("42");
        assertThatThrownBy(() -> decoder(NOW.plusSeconds(3601)).decode(token)).isInstanceOf(JwtValidationException.class);
    }

    @Test
    void rejectsShortOrMissingSecret() {
        assertThatThrownBy(() -> new JwtProperties("too-short", Duration.ofMinutes(60)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtProperties(null, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtProperties("가".repeat(10), null)) // 30 bytes
                .isInstanceOf(IllegalStateException.class);
        assertThat(new JwtProperties("가".repeat(11), null).accessTokenTtl()).isEqualTo(Duration.ofMinutes(60));
        assertThat(properties.toString()).doesNotContain(SECRET);
    }
}
