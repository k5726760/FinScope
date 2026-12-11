package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.function.Consumer;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X1, SPEC §10.1, AGENTS §9.5 인증): 실제 Spring Security 필터 체인·테스트 전용 DB로
 * <ul>
 *   <li>401: 토큰 없음·위조·만료·ver 없음·ver 형식 오류·ver 불일치·삭제된 사용자(/me와 금융 API 모두)</li>
 *   <li>403: 일반 사용자의 관리자 경로({@code /api/v1/admin/**}) → FORBIDDEN. 404: 다른 사용자 리소스(기존)</li>
 *   <li>500: 인증 조회 DB 오류 → 공통 형식 INTERNAL_ERROR, 컨트롤러 미실행, 401·403 아님, 내부 정보 미노출</li>
 *   <li>요청당 인증 조회 1회, 현재 DB 역할 사용, /me의 role·emailVerified, 미인증 사용자의 금융 API 차단(PX X6, 같은 JWT로 /me는 허용)</li>
 * </ul>
 * 관리자 API는 X7에서 만든다. 지금 관리자가 관리자 경로를 부르면 인가를 통과한 뒤 처리기가 없어 404다. 이 404는
 * "관리자 인가 통과"의 표시일 뿐 관리자 기능의 성공 응답이 아니다.
 * <p>
 * 역할·인증 상태는 이 테스트 DB에서만 SQL로 직접 바꾼다(X7 역할 관리 서비스·API를 미리 만들지 않는다).
 */
class TokenVersionAuthIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!demo";
    private static final String ADMIN_PATH = "/api/v1/admin/users";

    @MockitoSpyBean
    private AuthenticatedUserConverter converter;

    private AuthenticatedUserConverter spy() {
        return AopTestUtils.getUltimateTargetObject(converter);
    }

    @BeforeEach
    void resetSpy() {
        reset(spy());
    }

    private long idOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long tokenVersion(long userId) {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, userId);
    }

    private String login(String email) {
        Res res = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(res.status()).isEqualTo(200);
        return res.json().get("accessToken").asString();
    }

    private static long verClaim(String token) {
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        return JSON.readTree(payload).get("ver").asLong();
    }

    private static String sign(long userId, Consumer<JwtClaimsSet.Builder> extra) {
        var key = new SecretKeySpec(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject(Long.toString(userId))
                .issuedAt(now).expiresAt(now.plusSeconds(3600));
        extra.accept(claims);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()))
                .getTokenValue();
    }

    private void assertUnauthorized(Res res) {
        assertThat(res.status()).isEqualTo(401);
        assertThat(res.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(res.json().get("message").asString()).isEqualTo("로그인이 필요합니다.");
    }

    private String createTransaction(String token, String key) {
        Res res = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                "Authorization", bearer(token), "Idempotency-Key", key);
        assertThat(res.status()).isEqualTo(201);
        return res.json().get("transaction").get("id").asString();
    }

    // ------------------------------------------------------------------ 발급

    @Test
    void loginTokenCarriesTheCurrentTokenVersion() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");

        assertThat(verClaim(token)).isZero();
        jdbcTemplate.update("UPDATE users SET token_version = 3 WHERE id = ?", userId);
        String newer = login("demo@example.com");

        assertThat(verClaim(newer)).isEqualTo(3L);
        assertThat(get("/api/v1/me", "Authorization", bearer(newer)).status()).isEqualTo(200);
        assertUnauthorized(get("/api/v1/me", "Authorization", bearer(token)));
    }

    // ------------------------------------------------------------------ 401

    @Test
    void tokensWithoutVersionOrWithInvalidVersionAreUnauthorizedOnEveryProtectedApi() {
        signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");

        String legacy = sign(userId, c -> { });                       // PX 이전 발급 형식
        String negative = sign(userId, c -> c.claim("ver", -1L));
        String text = sign(userId, c -> c.claim("ver", "0"));
        String fraction = sign(userId, c -> c.claim("ver", 0.0d));
        String overflow = sign(userId, c -> c.claim("ver", new java.math.BigInteger("18446744073709551616")));
        String mismatch = sign(userId, c -> c.claim("ver", 1L));      // DB는 0
        for (String bad : new String[] {legacy, negative, text, fraction, overflow, mismatch}) {
            assertUnauthorized(get("/api/v1/me", "Authorization", bearer(bad)));
            assertUnauthorized(get("/api/v1/me/transactions", "Authorization", bearer(bad)));
            assertUnauthorized(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(bad)));
        }
        assertThat(tokenVersion(userId)).isZero();
        assertThat(get("/api/v1/me", "Authorization", bearer(sign(userId, c -> c.claim("ver", 0L)))).status())
                .isEqualTo(200);
    }

    @Test
    void missingForgedAndExpiredTokensStayUnauthorized() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");
        String forged = token.substring(0, token.length() - 2) + (token.endsWith("AA") ? "BB" : "AA");
        String expired = sign(userId, c -> c.claim("ver", 0L).issuedAt(Instant.now().minusSeconds(7200))
                .expiresAt(Instant.now().minusSeconds(3600)));

        assertUnauthorized(get("/api/v1/me/transactions"));
        assertUnauthorized(get("/api/v1/me/transactions", "Authorization", bearer(forged)));
        assertUnauthorized(get("/api/v1/me/transactions", "Authorization", bearer(expired)));
    }

    @Test
    void deletedUserIsUnauthorizedOnEveryProtectedApiNotOnlyMe() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", idOf("demo@example.com"));

        assertUnauthorized(get("/api/v1/me", "Authorization", bearer(token)));
        assertUnauthorized(get("/api/v1/me/transactions", "Authorization", bearer(token)));
        assertUnauthorized(get("/api/v1/me/alerts", "Authorization", bearer(token)));
        assertUnauthorized(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token)));
    }

    // ------------------------------------------------------------------ 403·404

    @Test
    void ordinaryUserOnAdminPathIsForbiddenAndOwnershipStaysNotFound() {
        String tokenA = signupVerifiedAndLogin("a@example.com", PASSWORD);   // X6: 금융 API 사용 준비
        String tokenB = signupVerifiedAndLogin("b@example.com", PASSWORD);
        String txOfA = createTransaction(tokenA, "x1-owner-key-1");

        Res forbidden = get(ADMIN_PATH, "Authorization", bearer(tokenB), "X-Request-Id", "trace-x1-403");
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(forbidden.json().get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(forbidden.json().get("traceId").asString()).isEqualTo("trace-x1-403");
        assertThat(forbidden.json().has("errors")).isFalse();
        assertThat(postJson(ADMIN_PATH, "{}", "Authorization", bearer(tokenB)).status()).isEqualTo(403);

        Res foreign = get("/api/v1/me/transactions/" + txOfA, "Authorization", bearer(tokenB));
        assertThat(foreign.status()).isEqualTo(404);   // 소유권 위반은 403이 아니라 404 (AGENTS §5)
        assertThat(foreign.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertUnauthorized(get(ADMIN_PATH));            // 토큰 없음은 401이 먼저
    }

    /**
     * A. 인증 변환기가 JWT가 아니라 현재 DB 역할을 쓰는지 (테스트용 상태 구성): token_version을 바꾸지 않고 역할만 SQL로 바꾼다.
     * 실제 역할 변경 경로(X7)는 항상 token_version을 함께 올리므로 이 상태는 운영에서 생기지 않는다.
     */
    @Test
    void authorizationUsesTheRoleReadFromTheDatabaseOnEveryRequest() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");
        assertThat(get(ADMIN_PATH, "Authorization", bearer(token)).status()).isEqualTo(403);

        jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", userId);
        Res passed = get(ADMIN_PATH, "Authorization", bearer(token));
        assertThat(passed.status()).isEqualTo(404);     // 인가 통과(관리자 API는 X7) → 처리기 없음
        assertThat(passed.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");

        jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id = ?", userId);
        assertThat(get(ADMIN_PATH, "Authorization", bearer(token)).status()).isEqualTo(403);
    }

    /**
     * B. 실제 역할 변경 계약을 모사 (SPEC §10.1·§10.5): 역할 변경과 token_version + 1을 한 문장(한 트랜잭션)으로 한다.
     * 기존 JWT는 401, 다시 로그인한 JWT는 현재 역할을 반영하고, 회수 뒤에는 관리자였던 JWT도 401이다.
     */
    @Test
    void simulatedRoleChangeWithVersionBumpInvalidatesOldTokensAndNewLoginReflectsTheRole() {
        String userToken = signupVerifiedAndLogin("demo@example.com", PASSWORD);   // X6: 금융 API 사용 준비
        String otherToken = signupVerifiedAndLogin("other@example.com", PASSWORD);
        String txOfOther = createTransaction(otherToken, "x1-other-key-1");
        long userId = idOf("demo@example.com");

        jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN', token_version = token_version + 1 WHERE id = ?", userId);
        assertUnauthorized(get("/api/v1/me", "Authorization", bearer(userToken)));
        assertUnauthorized(get(ADMIN_PATH, "Authorization", bearer(userToken)));

        String adminToken = login("demo@example.com");
        assertThat(verClaim(adminToken)).isEqualTo(1L);
        JsonNode me = get("/api/v1/me", "Authorization", bearer(adminToken)).json();
        assertThat(me.get("role").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(me.get("email").asString()).isEqualTo("demo@example.com");   // 관리자도 /me는 본인 정보
        assertThat(get(ADMIN_PATH, "Authorization", bearer(adminToken)).status()).isEqualTo(404);   // 인가 통과
        assertThat(get("/api/v1/me/transactions/" + txOfOther, "Authorization", bearer(adminToken)).status())
                .isEqualTo(404);   // 관리자도 다른 사용자 금융 데이터 접근 없음

        jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER', token_version = token_version + 1 WHERE id = ?", userId);
        assertUnauthorized(get(ADMIN_PATH, "Authorization", bearer(adminToken)));
        assertUnauthorized(get("/api/v1/me", "Authorization", bearer(adminToken)));

        String demoted = login("demo@example.com");
        assertThat(get(ADMIN_PATH, "Authorization", bearer(demoted)).status()).isEqualTo(403);
        assertThat(get("/api/v1/me", "Authorization", bearer(demoted)).json().get("role").asString())
                .isEqualTo("ROLE_USER");
    }

    // ------------------------------------------------------------------ 500 (fail-closed)

    @Test
    void lookupFailureIs500CommonFormatWithoutRunningTheControllerOrLeakingDetails() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");
        long ledgerBefore = jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
        doThrow(new DataAccessResourceFailureException("SELECT id, role FROM users WHERE id = " + userId + " demo@example.com"))
                .when(spy()).loadState(anyLong());

        Res me = get("/api/v1/me", "Authorization", bearer(token), "X-Request-Id", "trace-x1-500");
        Res logout = postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token));
        Res create = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                "Authorization", bearer(token), "Idempotency-Key", "x1-500-key");
        Res admin = get(ADMIN_PATH, "Authorization", bearer(token));

        for (Res res : new Res[] {me, logout, create, admin}) {
            assertThat(res.status()).isEqualTo(500);                    // 401·403·404가 아니다
            assertThat(res.header("Content-Type")).startsWith("application/json");   // /error·HTML 아님
            JsonNode body = res.json();
            assertThat(body.get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(body.has("errors")).isFalse();
            assertThat(res.body()).doesNotContain("SELECT", "users", "demo@example.com", "DataAccess", "Exception",
                    token, "password");
        }
        assertThat(me.json().get("traceId").asString()).isEqualTo("trace-x1-500");
        // 컨트롤러가 실행되지 않았다: 버전·거래·멱등성 키·이벤트 변화 없음
        assertThat(tokenVersion(userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId))
                .isEqualTo(ledgerBefore);
        for (String table : new String[] {"transactions", "idempotency_keys", "outbox_events"}) {
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }

        reset(spy());   // DB 조회가 회복되면 같은 토큰으로 정상 인증
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ 조회 횟수·/me·X6 계약

    @Test
    void exactlyOneAuthenticationLookupPerRequest() {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = idOf("demo@example.com");

        for (String path : new String[] {"/api/v1/me", "/api/v1/me/transactions", ADMIN_PATH}) {
            clearInvocations(spy());
            get(path, "Authorization", bearer(token));
            verify(spy(), times(1)).loadState(userId);
        }
        clearInvocations(spy());
        get("/api/v1/categories");   // 공개 API는 토큰이 없으면 조회하지 않는다
        verify(spy(), times(0)).loadState(anyLong());
    }

    @Test
    void meReturnsRoleAndEmailVerifiedAndEmailVerificationDoesNotBumpTheVersion() {
        Res signup = postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD));
        assertThat(signup.json().has("role")).isFalse();             // 회원가입 응답은 그대로 (API §9.2)
        assertThat(signup.json().has("emailVerified")).isFalse();
        String token = login("demo@example.com");
        long userId = idOf("demo@example.com");

        JsonNode me = get("/api/v1/me", "Authorization", bearer(token)).json();
        assertThat(me.get("userId").asLong()).isEqualTo(userId);
        assertThat(me.get("email").asString()).isEqualTo("demo@example.com");
        assertThat(me.get("createdAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+09:00");
        assertThat(me.get("role").asString()).isEqualTo("ROLE_USER");
        assertThat(me.get("emailVerified").asBoolean()).isFalse();
        assertThat(me.has("passwordHash")).isFalse();
        assertThat(me.has("tokenVersion")).isFalse();

        jdbcTemplate.update("UPDATE users SET email_verified_at = now() WHERE id = ?", userId);   // 테스트 DB에서만
        Res after = get("/api/v1/me", "Authorization", bearer(token));
        assertThat(after.status()).isEqualTo(200);                    // 인증 완료는 token_version을 올리지 않는다
        assertThat(after.json().get("emailVerified").asBoolean()).isTrue();
        assertThat(tokenVersion(userId)).isZero();
    }

    @Test
    void unverifiedUserIsBlockedFromFinancialApisSinceX6ButKeepsMe() {
        // X1에서 "X6 이전에는 미인증 사용자도 금융 API 허용"을 고정했던 자리. X6(2026-12-11 U1·U2)부터 계약이 403으로 바뀐다.
        String token = signupAndLogin("demo@example.com", PASSWORD);
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at IS NULL FROM users", Boolean.class)).isTrue();

        for (Res res : new Res[] {get("/api/v1/me/transactions", "Authorization", bearer(token)),
                postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                        "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                        "Authorization", bearer(token), "Idempotency-Key", "x1-unverified-key"),
                get("/api/v1/me/alerts", "Authorization", bearer(token))}) {
            assertThat(res.status()).isEqualTo(403);
            assertThat(res.json().get("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);   // 같은 JWT, /me는 허용
    }

    @Test
    void corsExposesRetryAfter() {
        Res res = postJson("/api/v1/auth/signup", signupJson("demo@example.com", PASSWORD), "Origin", TEST_CORS_ORIGIN);

        assertThat(res.header("Access-Control-Expose-Headers")).contains("ETag", "X-Request-Id", "Location", "Retry-After");
    }
}
