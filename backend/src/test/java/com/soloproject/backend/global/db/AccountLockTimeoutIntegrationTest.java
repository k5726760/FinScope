package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PX X1, SPEC §10.8, AGENTS §9.5 잠금 대기): 같은 사용자의 users 행을 다른 트랜잭션이 CSV 적재와 같은 강도
 * ({@code FOR NO KEY UPDATE})로 잡고 있는 동안 모든 기기 로그아웃은 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}이고
 * 아무것도 반영되지 않는다(token_version 그대로, 기존 토큰 유효). 잠금을 잡은 트랜잭션은 영향 없이 커밋된다.
 * 잠금을 잡는 쪽은 주입된 테스트 DataSource의 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님).
 */
class AccountLockTimeoutIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!demo";

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void releaseLock() {
        releaseHolder.countDown();
    }

    private long column(String name, long userId) {
        return jdbcTemplate.queryForObject("SELECT " + name + " FROM users WHERE id = ?", Long.class, userId);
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
    void logoutAllWaitsAtMostFiveSecondsThenFailsWithResourceBusyAndChangesNothing() throws Exception {
        String token = signupAndLogin("demo@example.com", PASSWORD);
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users", Long.class);
        long ledgerBefore = column("ledger_version", userId);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(userId, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token),
                "Origin", TEST_CORS_ORIGIN, "X-Request-Id", "trace-x1-503");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo("trace-x1-503");
        assertThat(busy.json().has("errors")).isFalse();
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.header("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", "users");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);   // 잠금 대기 제한 5초, 자동 재시도 없음
        assertThat(column("token_version", userId)).isZero();   // 전체 롤백
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);   // 인증 조회는 잠금 없이 읽는다

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);                        // 잡고 있던 트랜잭션(적재 역할)은 영향 없이 커밋
        assertThat(column("ledger_version", userId)).isEqualTo(ledgerBefore + 1);
        assertThat(column("token_version", userId)).isZero();

        assertThat(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token)).status()).isEqualTo(204);
        assertThat(column("token_version", userId)).isEqualTo(1L);
    }

    @Test
    void lockTimeoutIsTransactionLocalAndDoesNotChangeTheSessionOrDatabaseDefault() {
        String before = jdbcTemplate.queryForObject("SHOW lock_timeout", String.class);
        String token = signupAndLogin("demo@example.com", PASSWORD);

        assertThat(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token)).status()).isEqualTo(204);

        assertThat(jdbcTemplate.queryForObject("SHOW lock_timeout", String.class)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_db_role_setting WHERE array_to_string(setconfig, ',') LIKE '%lock_timeout%'",
                Integer.class)).isZero();
    }
}
