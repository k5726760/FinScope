package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PX X3, SPEC §10.8·§10.4 R10, AGENTS §9.5 잠금 대기): 같은 사용자의 users 행을 다른 트랜잭션이 CSV 적재와 같은 강도
 * ({@code FOR NO KEY UPDATE})로 잡고 있는 동안 비밀번호 변경은 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}이고 자동 재시도하지
 * 않으며 아무것도 반영되지 않는다(해시·token_version·재설정 토큰 그대로, 기존 토큰 유효). 잠금을 잡은 트랜잭션은 영향 없이 커밋된다.
 * 잠금을 잡는 쪽은 주입된 테스트 연결 풀의 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님). 현재 비밀번호는 맞으므로 실패 예약은
 * 되돌려진 상태로 남는다.
 */
class PasswordChangeLockTimeoutIntegrationTest extends HttpApiTest {

    private static final String EMAIL = "x3-busy@example.com";
    private static final String OLD = "Passw0rd!old";
    private static final String NEW = "N3w-Passw0rd!";

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void releaseLock() {
        releaseHolder.countDown();
    }

    private Map<String, Object> userState(long userId) {
        return jdbcTemplate.queryForMap("SELECT password_hash, token_version, ledger_version FROM users WHERE id = ?", userId);
    }

    private Map<String, Object> tokenRow(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    /** 별도 연결에서 users 행을 FOR NO KEY UPDATE로 잡고, 놓기 직전에 적재처럼 ledger_version을 올린 뒤 커밋한다 */
    private CompletableFuture<Void> holdUserRow(long userId, CountDownLatch locked) {
        return CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                    ps.setLong(1, userId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                    }
                }
                locked.countDown();
                assertThat(releaseHolder.await(60, TimeUnit.SECONDS)).isTrue();
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?")) {
                    ps.setLong(1, userId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void changeWaitsAtMostFiveSecondsThenFailsWithResourceBusyAndChangesNothing() throws Exception {
        String token = signupAndLogin(EMAIL, OLD);
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long resetToken = jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?) RETURNING id
                """, Long.class, userId, "9".repeat(64), Timestamp.from(now.minusSeconds(60)),
                Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
        Map<String, Object> before = userState(userId);
        Map<String, Object> tokenBefore = tokenRow(resetToken);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(userId, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = putJson("/api/v1/me/password", json("currentPassword", OLD, "newPassword", NEW),
                "Authorization", bearer(token), "Origin", TEST_CORS_ORIGIN, "X-Request-Id", "trace-x3-503");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo("trace-x3-503");
        assertThat(busy.json().has("errors")).isFalse();
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.header("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", "users", OLD, NEW);
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);              // 잠금 대기 제한 5초, 자동 재시도 없음
        assertThat(userState(userId)).isEqualTo(before);                    // 해시·버전 그대로(전체 롤백)
        assertThat(tokenRow(resetToken)).isEqualTo(tokenBefore);            // 재설정 토큰도 그대로
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);   // 기존 토큰 유효
        assertThat(RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER,
                String.valueOf(userId))).isZero();                          // 현재 비밀번호는 맞았으므로 예약은 되돌려짐

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);                                   // 잡고 있던 트랜잭션(적재 역할)은 영향 없이 커밋
        assertThat(((Number) userState(userId).get("ledger_version")).longValue())
                .isEqualTo(((Number) before.get("ledger_version")).longValue() + 1);
        assertThat(((Number) userState(userId).get("token_version")).longValue()).isZero();

        Res ok = putJson("/api/v1/me/password", json("currentPassword", OLD, "newPassword", NEW), "Authorization", bearer(token));
        assertThat(ok.status()).isEqualTo(204);
        assertThat(((Number) userState(userId).get("token_version")).longValue()).isEqualTo(1L);
        assertThat(tokenRow(resetToken).get("revoked_at")).isNotNull();
    }
}
