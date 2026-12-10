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

    /**
     * 2026-12-03 P6-7d 개선 WU-A 보완(사용자 승인 계약 변경): 회원가입 비밀번호는 8~20자, 공백 제외 출력 가능한 ASCII만.
     * 이전 테스트(한글 24자 = 72바이트 가입 허용)는 이전 정책의 기대값이었다. 이전 정책으로 저장된 해시의 로그인은 계속 된다.
     */
    @Test
    void signupPasswordPolicyIsAsciiEightToTwentyButLegacyPasswordsStillLogIn() {
        // "72"를 포함한 유효한 X-Request-Id(영숫자·._:- 100자 이하)를 보내 traceId에 "72"가 있어도 문구 단언이 결정적으로 통과하는지 확인
        Res korean = postJson("/api/v1/auth/signup", signupJson("a@example.com", "가".repeat(24)), "X-Request-Id", "trace-72-signup");
        assertThat(korean.status()).isEqualTo(400);
        assertThat(korean.json().get("errors").findValuesAsString("field")).containsOnly("password");
        assertThat(korean.json().get("errors").findValuesAsString("message")).contains("비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.");
        assertThat(korean.json().get("traceId").asString()).isEqualTo("trace-72-signup").contains("72");
        assertThat(korean.header("X-Request-Id")).isEqualTo("trace-72-signup");
        assertThat(korean.body()).doesNotContain("가가가");   // 비밀번호 원문 미노출은 응답 전체로 계속 확인
        assertThat(userMessages(korean)).hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(m -> assertThat(m).doesNotContain("72", "바이트"));   // 72바이트 안내는 사용자 문구에 없음

        Res tooLong = postJson("/api/v1/auth/signup", signupJson("c@example.com", "a".repeat(21)));
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(tooLong.json().get("errors").findValuesAsString("message")).containsExactly("비밀번호는 20자 이하로 입력해 주세요.");

        assertThat(postJson("/api/v1/auth/signup", signupJson("d@example.com", "a".repeat(20))).status()).isEqualTo(201);
        assertThat(postJson("/api/v1/auth/signup", signupJson("e@example.com", "12345678")).status()).isEqualTo(201);

        // 이전 정책으로 가입한 사용자(한글·20자 초과·공백 포함 비밀번호)를 해시로 직접 넣고 기존 로그인 계약으로 인증한다
        org.springframework.security.crypto.password.PasswordEncoder bcrypt =
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(
                        com.soloproject.backend.global.config.SecurityConfig.BCRYPT_STRENGTH);
        for (String[] legacy : new String[][] {{"legacy-ko@example.com", "가".repeat(24)},
                {"legacy-long@example.com", "Legacy-password-longer-than-20"}, {"legacy-space@example.com", "pass word 123"}}) {
            jdbcTemplate.update("INSERT INTO users (email, password_hash, role) VALUES (?, ?, 'ROLE_USER')", legacy[0],
                    bcrypt.encode(legacy[1]));
            assertThat(postJson("/api/v1/auth/login", signupJson(legacy[0], legacy[1])).status()).as(legacy[0]).isEqualTo(200);
        }
        // 대소문자 구분: 대소문자만 다른 비밀번호는 실패(없는 계정과 같은 응답)
        assertThat(postJson("/api/v1/auth/signup", signupJson("case@example.com", "Password123")).status()).isEqualTo(201);
        assertThat(postJson("/api/v1/auth/login", signupJson("case@example.com", "Password123")).status()).isEqualTo(200);
        Res wrongCase = postJson("/api/v1/auth/login", signupJson("case@example.com", "password123"));
        assertThat(wrongCase.status()).isEqualTo(401);
        assertThat(wrongCase.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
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
    void loginReturnsHs256TokenWithOnlySubIatExpVer() {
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
        assertThat(claims.propertyNames()).containsExactlyInAnyOrder("sub", "iat", "exp", "ver");   // PX X1 (SPEC §10.1)
        assertThat(claims.get("ver").asLong()).isZero();   // 새 사용자의 token_version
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
        assertThat(body.get("message").asString()).isEqualTo("로그인이 필요합니다.");   // F1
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
            assertThat(res.json().get("message").asString()).isEqualTo("로그인이 필요합니다.");   // F1: 원인을 드러내지 않는 같은 문구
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

    /**
     * 사용자에게 보이는 문구만 모은다: 최상위 message와 errors[].message(필드별 message가 없는 오류는 건너뛴다, API §1.5).
     * 응답 본문 전체에는 무작위 UUID traceId가 있어 숫자 부분 문자열("72") 부정 단언이 우연히 실패할 수 있다(2026-12-03 간헐 실패).
     */
    private static java.util.List<String> userMessages(Res r) {
        java.util.List<String> messages = new java.util.ArrayList<>();
        messages.add(r.json().get("message").asString());
        JsonNode errors = r.json().get("errors");
        if (errors != null) {
            errors.forEach(e -> {
                if (e.has("message")) {
                    messages.add(e.get("message").asString());
                }
            });
        }
        return messages;
    }

    private static String decode(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    /** 수동 서명 도우미. PX X1부터 유효한 토큰에는 ver(token_version, 새 사용자는 0)가 있어야 한다 (SPEC §10.1) */
    private static String sign(String secret, long userId, Instant issuedAt, long ttlSeconds) {
        var key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        var claims = JwtClaimsSet.builder().subject(Long.toString(userId))
                .issuedAt(issuedAt).expiresAt(issuedAt.plusSeconds(ttlSeconds)).claim("ver", 0L).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
