package com.soloproject.backend.account.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PY Y1, AGENTS §2 "PY 닉네임·프로필 사진 트랜잭션", SPEC §10.8): 같은 사용자의 users 행을 다른 트랜잭션이 CSV 적재와 같은 강도
 * ({@code FOR NO KEY UPDATE})로 잡고 있으면 닉네임 수정은 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}이고 아무것도 반영되지
 * 않는다. 잠금을 잡은 쪽은 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님). 잡은 트랜잭션은 영향 없이 커밋된다.
 */
class NicknameLockTimeoutY1IntegrationTest extends HttpApiTest {

    private static final String EMAIL = "y1-busy@example.com";
    private static final String PASSWORD = "Passw0rd!busy";

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void releaseLock() {
        releaseHolder.countDown();
    }

    private Map<String, Object> row(long userId) {
        return jdbcTemplate.queryForMap("SELECT nickname, profile_version, token_version, ledger_version, analysis_version FROM users "
                + "WHERE id = ?", userId);
    }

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
                try (PreparedStatement ps = c.prepareStatement("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?")) {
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
    void editWaitsAtMostFiveSecondsThenFailsWithResourceBusyAndChangesNothing() throws Exception {
        RateLimiterTestAccess.reset(rateLimiter);
        String jwt = signupAndLogin(EMAIL, PASSWORD);
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
        Map<String, Object> before = row(userId);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(userId, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = patchJson("/api/v1/me", "{\"nickname\":\"핀플래너\"}", "Authorization", bearer(jwt), "If-Match", "\"0\"",
                "Origin", TEST_CORS_ORIGIN, "X-Request-Id", "trace-y1-503");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).as(busy.body()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo("trace-y1-503");
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.header("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", "핀플래너");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);
        assertThat(row(userId)).isEqualTo(before);

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);
        assertThat(((Number) row(userId).get("ledger_version")).longValue())
                .isEqualTo(((Number) before.get("ledger_version")).longValue() + 1);
        Res ok = patchJson("/api/v1/me", "{\"nickname\":\"핀플래너\"}", "Authorization", bearer(jwt), "If-Match", "\"0\"");
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.header("ETag")).isEqualTo("\"1\"");
        assertThat(row(userId).get("token_version")).isEqualTo(before.get("token_version"));
    }
}
