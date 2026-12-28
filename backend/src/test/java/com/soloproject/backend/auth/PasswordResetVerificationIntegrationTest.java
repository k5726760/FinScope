package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (P7-11B, API §9.2, SPEC §10.3·§10.4): {@code POST /api/v1/auth/password-reset/verification}. 실제 HTTP + 테스트 전용 DB.
 * <ul>
 *   <li>유효 204·본문 없음, 만료 경계, 없음·위조·형식 불일치·만료·사용·폐기·목적 불일치·삭제된 사용자는 구분할 수 없는 같은 400 INVALID_TOKEN</li>
 *   <li>확인 전후 public 스키마 모든 테이블의 행이 같고 메일이 없다. 잠긴 행을 기다리지 않는다</li>
 *   <li>확인 뒤 만료·사용·폐기되면 최종 재설정이 거부한다. 동시 확인은 서로와 최종 재설정에 영향을 주지 않는다</li>
 *   <li>요청 제한은 IP 15분 30회·전체 1분 120회이고 최종 재설정의 한도와 따로 센다</li>
 *   <li>토큰·해시가 로그와 응답에 남지 않는다</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PasswordResetVerificationIntegrationTest extends HttpApiTest {

    private static final Instant NOW = Instant.parse("2026-12-28T03:00:00Z");   // 1분·15분 창의 시작
    private static final String PATH = "/api/v1/auth/password-reset/verification";
    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String OLD = "Passw0rd!p711";
    private static final String NEW = "N3w-Passw0rd!p7";
    private static final String LOOPBACK_KEY = "127.0.0.1";
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;
    @Autowired private MockMvc mockMvc;
    @Autowired private DataSource dataSource;

    @BeforeEach
    void alignClock() {
        clock.set(NOW);
    }

    private long signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, OLD)).status()).isEqualTo(201);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private Res verify(String token) {
        return postJson(PATH, json("token", token));
    }

    private Res confirm(String token) {
        return postJson(CONFIRM, json("token", token, "newPassword", NEW));
    }

    private long insertToken(long userId, AccountTokenPurpose purpose, String raw, Instant expires, Instant used, Instant revoked) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, purpose.name(), AccountTokenCodec.hash(raw), Timestamp.from(expires.minus(Duration.ofMinutes(15))),
                Timestamp.from(expires), used == null ? null : Timestamp.from(used), revoked == null ? null : Timestamp.from(revoked));
    }

    private String activeToken(long userId, Instant expires) {
        String raw = CODEC.newRawToken();
        insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, raw, expires, null, null);
        return raw;
    }

    /** public 스키마 모든 테이블의 행 내용 해시. 확인이 아무것도 바꾸지 않았는지 본다 */
    private Map<String, String> database() {
        Map<String, String> rows = new TreeMap<>();
        for (String table : jdbcTemplate.queryForList("SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class)) {
            rows.put(table, jdbcTemplate.queryForObject(
                    "SELECT count(*) || ':' || md5(coalesce(string_agg(t::text, '|' ORDER BY t::text), '')) FROM public.\"" + table + "\" t",
                    String.class));
        }
        assertThat(rows).containsKeys("users", "account_tokens", "outbox_events", "admin_audit_logs");
        return rows;
    }

    private static void assertInvalidToken(Res r) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
        assertThat(r.json().get("message").asString()).isEqualTo("링크가 만료되었거나 사용할 수 없습니다.");
        assertThat(r.header("Retry-After")).isNull();
        assertThat(r.header("cache-control")).contains("no-store");
    }

    private static void assertTooMany(Res r, String retryAfter) {
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(r.json().has("errors")).isFalse();
    }

    private int count(RateLimitPolicy policy, String key) {
        return RateLimiterTestAccess.currentCount(rateLimiter, policy, key);
    }

    // ------------------------------------------------------------------ 유효·무효

    @Test
    void aUsableLinkIs204RepeatedlyWithoutChangingAnyRowAndStillResetsThePassword(CapturedOutput output) {
        long id = signup("p711-ok@example.com");
        String raw = activeToken(id, NOW.plus(Duration.ofMinutes(10)));
        Map<String, String> before = database();

        for (int i = 0; i < 3; i++) {
            Res r = verify(raw);
            assertThat(r.status()).isEqualTo(204);
            assertThat(r.body()).isEmpty();
            assertThat(r.header("cache-control")).contains("no-store");
        }

        assertThat(database()).isEqualTo(before);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(confirm(raw).status()).isEqualTo(204);
        assertInvalidToken(verify(raw));                                      // 사용한 뒤에는 쓸 수 없다
        assertThat(output.getAll()).doesNotContain(raw, AccountTokenCodec.hash(raw), "p711-ok@example.com", NEW);
    }

    @Test
    void everyUnusableTokenIsTheSameInvalidTokenAndChangesNothing(CapturedOutput output) {
        long id = signup("p711-invalid@example.com");
        String expiredNow = CODEC.newRawToken();
        String past = CODEC.newRawToken();
        String used = CODEC.newRawToken();
        String revoked = CODEC.newRawToken();
        String verification = CODEC.newRawToken();
        Instant later = NOW.plus(Duration.ofMinutes(5));
        // 활성 토큰은 사용자·목적마다 1개뿐이라 만료된 토큰은 서로 다른 회원에게 둔다
        insertToken(id, AccountTokenPurpose.PASSWORD_RESET, expiredNow, NOW, null, null);                 // 만료 시각 = 지금
        insertToken(signup("p711-past@example.com"), AccountTokenPurpose.PASSWORD_RESET, past, NOW.minusSeconds(1), null, null);
        insertToken(id, AccountTokenPurpose.PASSWORD_RESET, used, later, NOW.minusSeconds(10), null);
        insertToken(id, AccountTokenPurpose.PASSWORD_RESET, revoked, later, null, NOW.minusSeconds(10));
        jdbcTemplate.update("UPDATE account_tokens SET token_hash = ? WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION'",
                AccountTokenCodec.hash(verification), id);                                                // 아직 유효한 이메일 인증 토큰
        long gone = signup("p711-gone@example.com");
        String goneToken = activeToken(gone, later);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", gone);
        String unknown = CODEC.newRawToken();
        Map<String, String> before = database();

        List<String> bad = List.of(expiredNow, past, used, revoked, verification, goneToken, unknown, "abc", "x".repeat(256),
                " " + unknown.substring(1), "+" + unknown.substring(1));
        for (String raw : bad) {
            Res r = verify(raw);
            assertInvalidToken(r);
            assertThat(r.body()).doesNotContain(raw, "p711-", "@example.com");
        }

        assertThat(database()).isEqualTo(before);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(output.getAll()).doesNotContain(expiredNow, past, used, revoked, verification, goneToken, unknown);
    }

    @Test
    void theExpiryBoundaryIsExclusive() {
        String raw = activeToken(signup("p711-boundary@example.com"), NOW.plus(Duration.ofMinutes(15)));

        clock.set(NOW.plus(Duration.ofMinutes(15)).minusNanos(1_000));        // 만료 1마이크로초 전
        assertThat(verify(raw).status()).isEqualTo(204);
        clock.set(NOW.plus(Duration.ofMinutes(15)));                          // 만료 시각과 같음
        assertInvalidToken(verify(raw));
    }

    // ------------------------------------------------------------------ 요청 형식·접근

    @Test
    void missingBlankOverlongAndUnknownFieldsFollowTheExistingRequestContract() {
        String raw = activeToken(signup("p711-format@example.com"), NOW.plus(Duration.ofMinutes(10)));
        for (Res r : List.of(postJson(PATH, "{}"), verify(""), verify("   "), verify("x".repeat(257)))) {
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(r.json().get("errors").findValuesAsString("field")).containsExactly("token");
            assertThat(r.body()).doesNotContain("x".repeat(20));
        }
        Res unknown = postJson(PATH, json("token", raw, "newPassword", NEW));   // 비밀번호는 받지 않는다
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("errors").get(0).get("field").asString()).isEqualTo("newPassword");
        assertThat(unknown.body()).doesNotContain(raw, NEW);
        assertThat(postJson(PATH, "{broken").status()).isEqualTo(400);
        assertThat(verify(raw).status()).isEqualTo(204);
    }

    @Test
    void onlyPostIsOpenAndAnInvalidBearerHeaderIsRejectedBeforeTheLimiter() {
        String raw = activeToken(signup("p711-access@example.com"), NOW.plus(Duration.ofMinutes(10)));
        assertThat(get(PATH).status()).isEqualTo(401);
        assertThat(get(PATH + "?token=x").status()).isEqualTo(401);
        assertThat(postJson(PATH, json("token", raw), "Authorization", "Bearer not-a-jwt").status()).isEqualTo(401);
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_TOTAL, null)).isZero();
    }

    // ------------------------------------------------------------------ 확인 뒤 상태 변경

    @Test
    void theFinalResetRejectsALinkThatExpiredWasUsedOrWasRevokedAfterTheCheck() {
        long id = signup("p711-after@example.com");
        String hash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id);
        String raw = activeToken(id, NOW.plus(Duration.ofMinutes(1)));
        for (String change : List.of("revoked_at", "used_at")) {
            assertThat(verify(raw).status()).isEqualTo(204);
            jdbcTemplate.update("UPDATE account_tokens SET " + change + " = ? WHERE token_hash = ?", Timestamp.from(NOW),
                    AccountTokenCodec.hash(raw));
            assertInvalidToken(confirm(raw));
            jdbcTemplate.update("UPDATE account_tokens SET " + change + " = NULL WHERE token_hash = ?", AccountTokenCodec.hash(raw));
        }

        assertThat(verify(raw).status()).isEqualTo(204);
        clock.set(NOW.plus(Duration.ofMinutes(1)));                           // 확인한 뒤 만료
        assertInvalidToken(confirm(raw));

        assertThat(jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id)).isEqualTo(hash);
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, id)).isZero();
    }

    // ------------------------------------------------------------------ 동시 요청·잠금

    @Test
    void concurrentChecksDoNotAffectEachOtherOrTheSingleReset() throws Exception {
        long id = signup("p711-race@example.com");
        String raw = activeToken(id, NOW.plus(Duration.ofMinutes(10)));
        Map<String, String> before = database();
        assertThat(together(8, () -> verify(raw).status())).containsOnly(204);
        assertThat(database()).isEqualTo(before);

        // 확인 6건과 최종 재설정 2건을 동시에: 재설정은 정확히 한 번만 성공하고, 확인은 204 또는 400뿐이다
        CyclicBarrier start = new CyclicBarrier(8);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Integer>> checks = new ArrayList<>();
            List<Future<Integer>> resets = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                boolean reset = i < 2;
                (reset ? resets : checks).add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return (reset ? confirm(raw) : verify(raw)).status();
                }));
            }
            assertThat(statuses(resets)).containsExactlyInAnyOrder(204, 400);
            assertThat(statuses(checks)).isSubsetOf(204, 400);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, id)).isEqualTo(1L);
        assertInvalidToken(verify(raw));
    }

    @Test
    void theCheckDoesNotWaitForLockedRows() throws Exception {
        long id = signup("p711-lock@example.com");
        String raw = activeToken(id, NOW.plus(Duration.ofMinutes(10)));
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (Statement st = other.createStatement()) {
                st.executeQuery("SELECT 1 FROM users WHERE id = " + id + " FOR UPDATE").close();
                st.executeQuery("SELECT 1 FROM account_tokens WHERE user_id = " + id + " FOR UPDATE").close();
                // 잠금을 쥔 채로 응답이 온다. 기다리면 이 트랜잭션이 끝나지 않으므로 여기서 멈춘다
                assertThat(verify(raw).status()).isEqualTo(204);
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }
        }
    }

    private static List<Integer> together(int n, Callable<Integer> call) throws Exception {
        CyclicBarrier start = new CyclicBarrier(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            return statuses(results);
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<Integer> statuses(List<Future<Integer>> futures) throws Exception {
        List<Integer> out = new ArrayList<>();
        for (Future<Integer> f : futures) {
            out.add(f.get(30, TimeUnit.SECONDS));
        }
        return out;
    }

    // ------------------------------------------------------------------ 요청 제한

    @Test
    void theThirtyFirstCheckFromOneIpIs429AndTheFinalResetLimitIsSeparate() {
        long id = signup("p711-ip@example.com");
        String raw = activeToken(id, NOW.plus(Duration.ofMinutes(14)));
        for (int i = 1; i <= 30; i++) {
            Res r = i % 2 == 0 ? postJson(PATH, json("token", raw), "X-Forwarded-For", "203.0.113." + i) : verify(CODEC.newRawToken());
            assertThat(r.status()).as("check %d", i).isEqualTo(i % 2 == 0 ? 204 : 400);
        }
        assertTooMany(postJson(PATH, json("token", raw), "X-Forwarded-For", "198.51.100.9"), "900");
        assertTooMany(postJson(PATH, "{broken json"), "900");                 // 본문을 읽기 전에 거부한다
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_IP, LOOPBACK_KEY)).isEqualTo(30);
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isZero();
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isZero();

        assertThat(confirm(raw).status()).isEqualTo(204);                    // 링크 확인이 막혀도 최종 재설정은 막히지 않는다
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(1);

        clock.set(NOW.plus(Duration.ofMinutes(15)).minusSeconds(1));
        assertTooMany(verify(CODEC.newRawToken()), "1");
        clock.set(NOW.plus(Duration.ofMinutes(15)));                          // 다음 15분 창
        assertInvalidToken(verify(CODEC.newRawToken()));
    }

    @Test
    void theFinalResetLimitDoesNotBlockTheCheck() {
        String raw = activeToken(signup("p711-confirm-limit@example.com"), NOW.plus(Duration.ofMinutes(10)));
        for (int i = 0; i < 10; i++) {
            assertInvalidToken(confirm(CODEC.newRawToken()));
        }
        assertTooMany(confirm(raw), "900");
        assertThat(verify(raw).status()).isEqualTo(204);
    }

    @Test
    void theTotalOf120PerMinuteAppliesAcrossIps() throws Exception {
        String body = json("token", CODEC.newRawToken());
        for (int ip = 1; ip <= 4; ip++) {                                     // 4 IP × 30 = 120
            for (int i = 0; i < 30; i++) {
                assertThat(from("10.0.8." + ip, body).getStatus()).isEqualTo(400);
            }
        }
        MockHttpServletResponse limited = from("10.0.9.1", body);
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isEqualTo("60");
        assertThat(JSON.readTree(limited.getContentAsString(StandardCharsets.UTF_8)).get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_IP, "10.0.9.1")).isZero();

        clock.set(NOW.plusSeconds(60));
        assertThat(from("10.0.9.1", body).getStatus()).isEqualTo(400);
    }

    private MockHttpServletResponse from(String remoteAddr, String body) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                .with(r -> {
                    r.setRemoteAddr(remoteAddr);
                    return r;
                })).andReturn().getResponse();
    }
}
