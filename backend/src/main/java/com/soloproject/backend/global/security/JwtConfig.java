package com.soloproject.backend.global.security;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Pattern;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/** HS256 JWT 검증 설정. 만료 판단은 주입받은 Clock 기준이며 허용 오차는 두지 않는다. */
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfig {

    private static final Pattern NUMERIC_SUBJECT = Pattern.compile("^[1-9][0-9]{0,18}$");

    @Bean
    public SecretKey jwtSigningKey(JwtProperties properties) {
        return new SecretKeySpec(properties.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSigningKey, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSigningKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        JwtTimestampValidator timestamps = new JwtTimestampValidator(Duration.ZERO);
        timestamps.setClock(clock);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamps, subjectValidator(), versionValidator()));
        return decoder;
    }

    /** sub는 사용자 ID(양의 정수)여야 하고, exp가 있어야 한다. */
    static OAuth2TokenValidator<Jwt> subjectValidator() {
        return jwt -> {
            String sub = jwt.getSubject();
            if (sub == null || !NUMERIC_SUBJECT.matcher(sub).matches() || jwt.getExpiresAt() == null) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "invalid subject", null));
            }
            return OAuth2TokenValidatorResult.success();
        };
    }

    /**
     * ver는 0 이상의 BIGINT 정수여야 한다 (SPEC §10.1 ③, PX X1). 없으면(PX 이전 발급 토큰 포함) 401이다.
     * JSON 정수는 Long(또는 Integer)으로만 받는다. 소수·지수 표기·BIGINT 범위를 넘는 수는 Double 등 다른 타입으로 읽히므로 거부하고,
     * 문자열·불리언도 거부한다. 절삭·반올림·오버플로로 다른 값으로 바꿔 받아들이지 않는다.
     */
    static OAuth2TokenValidator<Jwt> versionValidator() {
        return jwt -> tokenVersion(jwt) >= 0
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "invalid version", null));
    }

    /** ver 클레임 값. 없거나 정수 타입이 아니거나 음수면 -1 */
    static long tokenVersion(Jwt jwt) {
        Object ver = jwt.getClaims().get(JwtTokenService.VERSION_CLAIM);
        long value;
        if (ver instanceof Long l) {
            value = l;
        } else if (ver instanceof Integer i) {
            value = i;
        } else {
            return -1;
        }
        return value < 0 ? -1 : value;
    }
}
