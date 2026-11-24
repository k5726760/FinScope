package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** 회원가입·로그인·내 정보 API (API §2, AGENTS §9.2) — 실제 HTTP + 테스트 전용 DB */
class AuthApiIntegrationTest extends HttpApiTest {

    private static final String KST_SECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+09:00";
    private static final String PASSWORD = "Passw0rd!demo";

    // ------------------------------------------------------------------ 회원가입

    @Test
    void signupReturns201WithLocationAndStoresBcryptHash() {
        Res res = postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD));

        assertThat(res.status()).isEqualTo(201);
        assertThat(res.header("Location")).isEqualTo("/api/v1/me");
        JsonNode body = res.json();
        assertThat(body.get("userId").asLong()).isPositive();
        assertThat(body.get("email").asString()).isEqualTo("demo@example.com");
        assertThat(body.get("createdAt").asString()).matches(KST_SECONDS);
        assertThat(body.has("password")).isFalse();

        String hash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class,
                body.get("userId").asLong());
        assertThat(hash).startsWith("$2a$10$").doesNotContain(PASSWORD);
        assertThat(jdbcTemplate.queryForObject("SELECT role FROM users", String.class)).isEqualTo("ROLE_USER");
    }

    @Test
    void signupWithSameEmailIgnoringCaseReturns409() {
        assertThat(postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD)).status()).isEqualTo(201);

        Res dup = postJson("/api/v1/auth/signup", signupJson("DEMO@Example.COM", PASSWORD));

        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.json().get("code").asString()).isEqualTo("EMAIL_ALREADY_EXISTS");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(1);
    }

    @Test
    void signupValidationFailureReturns400WithFieldErrors() {
        Res res = postJson("/api/v1/auth/signup", signupJson("not-an-email", "short"));

        assertThat(res.status()).isEqualTo(400);
        JsonNode body = res.json();
        assertThat(body.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(body.get("errors").findValuesAsString("field")).contains("email", "password");
        assertThat(body.get("traceId").asString()).isEqualTo(res.header("X-Request-Id"));
        assertThat(body.get("timestamp").asString()).matches(KST_SECONDS);
    }

    @Test
    void passwordLimitIsCountedInUtf8Bytes() {
        String korean24 = "가".repeat(24); // 72 bytes
        String korean25 = "가".repeat(25); // 75 bytes — 글자 수(25)로는 통과하지만 바이트로 막아야 한다

        Res tooLong = postJson("/api/v1/auth/signup", signupJson("a@example.com", korean25));
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(tooLong.json().get("errors").findValuesAsString("field")).containsExactly("password");

        assertThat(postJson("/api/v1/auth/signup", signupJson("b@example.com", korean24)).status()).isEqualTo(201);
        assertThat(postJson("/api/v1/auth/login", signupJson("b@example.com", korean24)).status()).isEqualTo(200);
    }

    @Test
    void malformedJsonReturns400() {
        Res res = postJson("/api/v1/auth/signup", "{\"email\": ");

        assertThat(res.status()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(res.json().has("errors")).isFalse();
    }

    // ------------------------------------------------------------------ 로그인

    @Test
    void loginReturnsHs256TokenWithOnlySubIatExp() {
        long userId = postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD)).json()
                .get("userId").asLong();

        Res res = postJson("/api/v1/auth/login", signupJson("Demo@example.com", PASSWORD));

        assertThat(res.status()).isEqualTo(200);
        JsonNode body = res.json();
        assertThat(body.get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(body.get("expiresIn").asLong()).isEqualTo(3600);

        String[] parts = body.get("accessToken").asString().split("\\.");
        JsonNode header = JSON.readTree(decode(parts[0]));
        JsonNode claims = JSON.readTree(decode(parts[1]));
        assertThat(header.get("alg").asString()).isEqualTo("HS256");
        assertThat(claims.get("sub").asString()).isEqualTo(Long.toString(userId));
        assertThat(claims.get("exp").asLong() - claims.get("iat").asLong()).isEqualTo(3600);
        assertThat(claims.propertyNames()).containsExactlyInAnyOrder("sub", "iat", "exp");
        assertThat(parts[1]).doesNotContain("demo");
    }

    @Test
    void wrongPasswordAndUnknownEmailAreIndistinguishable() {
        postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD));

        Res wrongPassword = postJson("/api/v1/auth/login", signupJson("demo@example.com", "Wrong-password-1"));
        Res unknownEmail = postJson("/api/v1/auth/login", signupJson("nobody@example.com", PASSWORD));

        for (Res res : new Res[] {wrongPassword, unknownEmail}) {
            assertThat(res.status()).isEqualTo(401);
            assertThat(res.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        }
        assertThat(wrongPassword.json().get("message")).isEqualTo(unknownEmail.json().get("message"));
    }

    // ------------------------------------------------------------------ 내 정보·인증

    @Test
    void meReturnsAuthenticatedUser() {
        String token = signupAndLogin("demo@example.com", PASSWORD);

        Res res = get("/api/v1/me", "Authorization", bearer(token));

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.json().get("email").asString()).isEqualTo("demo@example.com");
        assertThat(res.json().get("createdAt").asString()).matches(KST_SECONDS);
    }

    @Test
    void userIdFromRequestIsIgnoredAndOnlyTokenSubjectIsUsed() {
        String tokenA = signupAndLogin("a@example.com", PASSWORD);
        long userB = postJson("/api/v1/auth/signup", signupJson("b@example.com", PASSWORD)).json()
                .get("userId").asLong();

        Res res = get("/api/v1/me?userId=" + userB, "Authorization", bearer(tokenA));

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.json().get("email").asString()).isEqualTo("a@example.com");
        assertThat(res.json().get("userId").asLong()).isNotEqualTo(userB);
    }

    @Test
    void missingTokenReturns401InCommonFormat() {
        Res res = get("/api/v1/me", "X-Request-Id", "req-abc-123");

        assertThat(res.status()).isEqualTo(401);
        JsonNode body = res.json();
        assertThat(body.get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(body.get("traceId").asString()).isEqualTo("req-abc-123");
        assertThat(res.header("X-Request-Id")).isEqualTo("req-abc-123");
        assertThat(body.has("errors")).isFalse();
    }

    @Test
    void tamperedForeignAndExpiredTokensReturn401() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users", Long.class);

        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("AA") ? "BB" : "AA");
        String foreign = sign("another-secret-that-is-long-enough-32bytes!!", userId, Instant.now(), 3600);
        String expired = sign(TEST_JWT_SECRET, userId, Instant.now().minusSeconds(7200), 3600);

        for (String bad : new String[] {tampered, foreign, expired, "not-a-jwt"}) {
            Res res = get("/api/v1/me", "Authorization", bearer(bad));
            assertThat(res.status()).as(bad).isEqualTo(401);
            assertThat(res.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        assertThat(get("/api/v1/me", "Authorization", bearer(sign(TEST_JWT_SECRET, userId, Instant.now(), 3600)))
                .status()).isEqualTo(200);
    }

    @Test
    void tokenForDeletedUserReturns401() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        jdbcTemplate.update("DELETE FROM users");

        assertThat(get("/api/v1/me", "Authorization", bearer(token)).json().get("code").asString())
                .isEqualTo("UNAUTHORIZED");
    }

    // ------------------------------------------------------------------ 요청 ID·404

    @Test
    void requestIdIsGeneratedOrSanitized() {
        Res generated = get("/api/v1/me");
        assertThat(generated.header("X-Request-Id")).matches("[0-9a-f-]{36}");
        assertThat(generated.json().get("traceId").asString()).isEqualTo(generated.header("X-Request-Id"));

        Res unsafe = get("/api/v1/me", "X-Request-Id", "x".repeat(101));
        assertThat(unsafe.header("X-Request-Id")).matches("[0-9a-f-]{36}");
    }

    @Test
    void unknownPathReturns401WithoutTokenAnd404WithToken() {
        assertThat(get("/api/v1/nothing-here").status()).isEqualTo(401);

        String token = signupAndLogin("demo@example.com", PASSWORD);
        Res res = get("/api/v1/nothing-here", "Authorization", bearer(token));
        assertThat(res.status()).isEqualTo(404);
        assertThat(res.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    // ------------------------------------------------------------------ CORS (API §1.4)

    @Test
    void corsPreflightAllowsConfiguredOriginOnly() {
        Res allowed = options("/api/v1/me",
                "Origin", TEST_CORS_ORIGIN,
                "Access-Control-Request-Method", "PATCH",
                "Access-Control-Request-Headers", "Authorization, If-Match, Idempotency-Key");
        assertThat(allowed.status()).isEqualTo(200);
        assertThat(allowed.header("Access-Control-Allow-Origin")).isEqualTo(TEST_CORS_ORIGIN);
        assertThat(allowed.header("Access-Control-Allow-Methods")).contains("PATCH");
        assertThat(allowed.header("Access-Control-Allow-Headers").toLowerCase())
                .contains("authorization", "if-match", "idempotency-key");
        assertThat(allowed.header("Access-Control-Allow-Credentials")).isNull();

        Res denied = options("/api/v1/me",
                "Origin", "http://evil.example",
                "Access-Control-Request-Method", "GET");
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.header("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void corsExposesEtagRequestIdAndLocation() {
        Res res = postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD), "Origin", TEST_CORS_ORIGIN);

        assertThat(res.status()).isEqualTo(201);
        assertThat(res.header("Access-Control-Expose-Headers")).contains("ETag", "X-Request-Id", "Location");
    }

    private static String decode(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    private static String sign(String secret, long userId, Instant issuedAt, long ttlSeconds) {
        var key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        var claims = JwtClaimsSet.builder().subject(Long.toString(userId))
                .issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(ttlSeconds)).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
