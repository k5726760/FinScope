package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.function.Consumer;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * 단위 테스트 (PX X1, SPEC §10.1 ③): JWT ver 클레임 발급·형식 검증. Spring 컨텍스트·DB 없이 실제 HS256 서명·디코더로 확인한다.
 * ver는 0 이상의 BIGINT 정수만 받는다. 없음·음수·문자열·불리언·소수·지수 표기·BIGINT 범위 초과는 절삭·변환 없이 거부한다.
 */
class JwtVersionClaimUnitTest {

    private static final String SECRET = "unit-test-only-secret-0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-12-10T01:00:00Z");
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JwtProperties properties = new JwtProperties(SECRET, Duration.ofMinutes(60));
    private final JwtConfig config = new JwtConfig();

    private JwtDecoder decoder() {
        return config.jwtDecoder(config.jwtSigningKey(properties), Clock.fixed(NOW.plusSeconds(5), SEOUL));
    }

    private static String sign(Consumer<JwtClaimsSet.Builder> extra) {
        var key = new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("42").issuedAt(NOW).expiresAt(NOW.plusSeconds(3600));
        extra.accept(claims);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()))
                .getTokenValue();
    }

    @Test
    void issuedTokenCarriesTheGivenVersionAndOnlyTheAgreedClaims() {
        JwtTokenService service = new JwtTokenService(config.jwtSigningKey(properties), properties,
                Clock.fixed(NOW, SEOUL));

        Jwt jwt = decoder().decode(service.issue(42L, 7L).value());

        assertThat(jwt.getClaims()).containsOnlyKeys("sub", "iat", "exp", "ver");
        assertThat(jwt.getClaims().get("ver")).isEqualTo(7L);
        assertThat(JwtConfig.tokenVersion(jwt)).isEqualTo(7L);
        assertThat(jwt.getClaims()).doesNotContainKeys("role", "roles", "scope", "email", "emailVerified");
    }

    @Test
    void issuingWithANegativeVersionIsRejected() {
        JwtTokenService service = new JwtTokenService(config.jwtSigningKey(properties), properties,
                Clock.fixed(NOW, SEOUL));

        assertThatThrownBy(() -> service.issue(42L, -1L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsZeroAndTheLargestBigintVersion() {
        assertThat(JwtConfig.tokenVersion(decoder().decode(sign(c -> c.claim("ver", 0L))))).isZero();
        assertThat(JwtConfig.tokenVersion(decoder().decode(sign(c -> c.claim("ver", Long.MAX_VALUE)))))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void rejectsTokenWithoutVersionIssuedBeforeX1() {
        String legacy = sign(c -> { });

        assertThatThrownBy(() -> decoder().decode(legacy)).isInstanceOf(JwtValidationException.class);
    }

    @Test
    void rejectsNegativeVersion() {
        assertThatThrownBy(() -> decoder().decode(sign(c -> c.claim("ver", -1L))))
                .isInstanceOf(JwtValidationException.class);
    }

    @Test
    void rejectsNonIntegerTypesWithoutTruncation() {
        Object[] invalid = {"0", "1", true, 1.0d, 1.5d, 1e2d,
                new BigInteger("9223372036854775808"),          // BIGINT 최대값 + 1
                new BigInteger("18446744073709551616")};        // 2^64 (절삭하면 0이 되는 값)
        for (Object value : invalid) {
            String token = sign(c -> c.claim("ver", value));
            assertThatThrownBy(() -> decoder().decode(token)).as(String.valueOf(value))
                    .isInstanceOf(JwtValidationException.class);
        }
    }

    @Test
    void tokenVersionHelperRejectsEverythingButNonNegativeLongOrInt() {
        assertThat(JwtConfig.tokenVersion(jwtWith(3))).isEqualTo(3L);
        assertThat(JwtConfig.tokenVersion(jwtWith(3L))).isEqualTo(3L);
        assertThat(JwtConfig.tokenVersion(jwtWith(-3L))).isEqualTo(-1L);
        assertThat(JwtConfig.tokenVersion(jwtWith(3.0d))).isEqualTo(-1L);
        assertThat(JwtConfig.tokenVersion(jwtWith("3"))).isEqualTo(-1L);
        assertThat(JwtConfig.tokenVersion(jwtWith(BigInteger.valueOf(3)))).isEqualTo(-1L);
        assertThat(JwtConfig.tokenVersion(Jwt.withTokenValue("t").header("alg", "HS256").subject("42").build()))
                .isEqualTo(-1L);
    }

    private static Jwt jwtWith(Object ver) {
        return Jwt.withTokenValue("t").header("alg", "HS256").subject("42").claim("ver", ver).build();
    }
}
