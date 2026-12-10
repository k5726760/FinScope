package com.soloproject.backend.global.security;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import javax.crypto.SecretKey;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

/**
 * Access 토큰 발급 (API §2.1): HS256, 클레임은 sub(사용자 ID)·iat·exp·ver(token_version, PX X1)만 넣는다.
 * 이메일 등 개인정보와 역할·이메일 인증 상태는 넣지 않는다(요청마다 DB에서 다시 읽는다, SPEC §10.1).
 * 서버는 토큰을 저장하지 않는다(stateless).
 */
@Service
public class JwtTokenService {

    private final JwtEncoder encoder;
    private final JwtProperties properties;
    private final Clock clock;

    public JwtTokenService(SecretKey jwtSigningKey, JwtProperties properties, Clock clock) {
        this.encoder = NimbusJwtEncoder.withSecretKey(jwtSigningKey).algorithm(MacAlgorithm.HS256).build();
        this.properties = properties;
        this.clock = clock;
    }

    /** JWT ver 클레임 이름 (SPEC §10.1). users.token_version과 비교한다 */
    public static final String VERSION_CLAIM = "ver";

    /**
     * @param tokenVersion 로그인 SELECT에서 password_hash와 함께 읽은 token_version. 검증 뒤 다시 읽은 값을 넘기지 않는다
     */
    public IssuedToken issue(long userId, long tokenVersion) {
        if (tokenVersion < 0) {
            throw new IllegalArgumentException("tokenVersion must not be negative");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = now.plus(properties.accessTokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(expiresAt)
                .claim(VERSION_CLAIM, tokenVersion)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, properties.accessTokenTtl().toSeconds());
    }

    public record IssuedToken(String value, long expiresInSeconds) {
        @Override
        public String toString() { // 토큰을 로그에 남기지 않는다 (AGENTS §5)
            return "IssuedToken[value=***, expiresInSeconds=" + expiresInSeconds + "]";
        }
    }
}
