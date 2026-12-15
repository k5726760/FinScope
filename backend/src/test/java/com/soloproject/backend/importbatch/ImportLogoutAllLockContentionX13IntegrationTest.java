package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * PX X13-A D4 (X1 이관 후보): <b>실제 CSV 적재 트랜잭션</b>과 모든 기기 로그아웃의 직접 잠금 경합, 그리고 실제 PostgreSQL 잠금 경합에서 나온
 * SQLSTATE 55P03의 직접 확인.
 * <ul>
 *   <li>적재 쪽은 운영 경로 그대로다: 업로드 API → 워커 {@code drain()} → {@code ImportLoader.load} 단일 트랜잭션(⓪ import 행 → ① users
 *       {@code FOR NO KEY UPDATE} → ③ 거래 INSERT → ledger_version + 1). 운영 코드의 테스트용 확장 지점 {@link ImportLoadHook}
 *       (COMPLETED 기록 직전, 트랜잭션 안)에서 멈춰 users 잠금을 쥔 상태를 만든다. 서비스·리포지토리를 모의하지 않는다.</li>
 *   <li>로그아웃 쪽은 실제 HTTP {@code POST /api/v1/me/logout-all}(독립 트랜잭션, {@code SET LOCAL lock_timeout = '5s'}).</li>
 *   <li>경합 증거: 로그아웃 세션이 {@code pg_stat_activity.wait_event_type = 'Lock'}이고 {@code pg_blocking_pids}에 적재 트랜잭션의
 *       backend pid(훅에서 같은 트랜잭션 연결로 읽음)가 있다.</li>
 *   <li>새 잠금 정책을 정하지 않는다. 두 순서(5초 초과·5초 전 해제)의 결과를 각각 기존 계약(SPEC §10.8·§3.0)으로만 확인한다.</li>
 * </ul>
 * 동시성 테스트이므로 {@code @Transactional} 롤백 방식을 쓰지 않는다(AGENTS §9.4). 끝나면 잠금 대기·idle in transaction 세션이 없는지 확인한다.
 */
@Import(ImportLogoutAllLockContentionX13IntegrationTest.PauseConfig.class)
class ImportLogoutAllLockContentionX13IntegrationTest extends ImportTestSupport {

    /** 훅을 멈추게 할지(테스트마다 켬), 멈춘 적재 트랜잭션의 backend pid, 멈춤·해제 신호 */
    static volatile boolean armed;
    static final AtomicLong LOADER_PID = new AtomicLong();
    static volatile CountDownLatch paused = new CountDownLatch(1);
    static volatile CountDownLatch release = new CountDownLatch(1);

    @TestConfiguration
    static class PauseConfig {
        @Bean
        ImportLoadHook pauseInsideLoadTransaction(JdbcTemplate jdbc) {
            return importId -> {
                if (!armed) {
                    return;
                }
                // 적재 트랜잭션에 묶인 연결: users 행 잠금을 쥔 바로 그 세션의 pid
                LOADER_PID.set(jdbc.queryForObject("SELECT pg_backend_pid()", Long.class));
                paused.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release signal did not arrive");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            };
        }
    }

    @Autowired
    private PlatformTransactionManager transactionManager;

    private CompletableFuture<Integer> loader;

    @BeforeEach
    void arm() {
        armed = true;
        LOADER_PID.set(0);
        paused = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    @AfterEach
    void disarmAndCheckCleanup() throws Exception {
        armed = false;
        release.countDown();
        if (loader != null) {
            loader.get(30, TimeUnit.SECONDS);
        }
        // 세션·트랜잭션·잠금 정리: 남은 잠금 대기·미부여 잠금·idle in transaction 세션 0
        assertThat(lockWaiters()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid = l.database "
                + "WHERE d.datname = current_database() AND NOT l.granted", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND state LIKE 'idle in transaction%' AND pid <> pg_backend_pid()", Long.class)).isZero();
    }

    // ------------------------------------------------------------------ 도우미

    private long column(String name, long userId) {
        return jdbcTemplate.queryForObject("SELECT " + name + " FROM users WHERE id = ?", Long.class, userId);
    }

    private long lockWaiters() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock'", Long.class);
    }

    /** 적재 트랜잭션 pid가 막고 있는 Lock 대기 세션 수 */
    private long waitersBlockedByLoader() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock' AND ?::int = ANY (pg_blocking_pids(pid))", Long.class, LOADER_PID.get());
    }

    private void awaitWaiterBlockedByLoader() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (waitersBlockedByLoader() < 1) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("logout-all did not wait on the CSV load transaction's lock");
            }
            Thread.onSpinWait();
        }
    }

    /** 업로드(실제 API)를 접수하고 워커를 별도 스레드에서 돌려 적재 트랜잭션이 훅에서 멈출 때까지 기다린다 */
    private long startPausedLoad(String token) throws InterruptedException {
        Res r = uploadKaggle(token, java.util.UUID.randomUUID().toString(), "x13.csv",
                kaggle("1/1/2018,A,10,debit,Shopping,X", "1/2/2018,B,20,debit,Shopping,X", "1/3/2018,C,30,debit,Shopping,X"),
                "1345");
        assertThat(r.status()).as(r.body()).isEqualTo(202);
        long importId = r.json().get("importId").asLong();
        loader = CompletableFuture.supplyAsync(this::drain);
        assertThat(paused.await(30, TimeUnit.SECONDS)).as("load transaction did not reach the hook").isTrue();
        assertThat(LOADER_PID.get()).isPositive();
        // 훅 시점: 적재 트랜잭션이 users 행(①)과 거래 INSERT(③)를 쥐고 아직 커밋 전 → 다른 세션에는 거래가 보이지 않는다
        assertThat(jdbcTemplate.queryForObject("SELECT state FROM pg_stat_activity WHERE pid = ?", String.class,
                LOADER_PID.get())).startsWith("idle in transaction");
        return importId;
    }

    private CompletableFuture<Res> logoutAllAsync(String token) {
        return CompletableFuture.supplyAsync(() -> postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token),
                "X-Request-Id", "trace-x13-contention"));
    }

    private void assertLoadCommittedConsistently(long userId, long importId, long ledgerBefore) {
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches WHERE id = ?", String.class, importId))
                .isEqualTo("COMPLETED");
        assertThat(jdbcTemplate.queryForObject("SELECT inserted_count FROM import_batches WHERE id = ?", Integer.class,
                importId)).isEqualTo(3);
        assertThat(txCount(userId)).isEqualTo(3);
        assertThat(column("ledger_version", userId)).isEqualTo(ledgerBefore + 1);
        // 적재가 만든 이벤트는 분류 요청 1건뿐이다. 로그아웃(token_version)은 Outbox 이벤트를 만들지 않는다(SPEC §10.1)
        assertThat(jdbcTemplate.queryForList("SELECT event_type FROM outbox_events WHERE user_id = ?", String.class, userId))
                .containsExactly("ClassificationRequested");
    }

    // ------------------------------------------------------------------ 시나리오

    @Test
    void csvLoadHoldingTheUserRowMakesLogoutAllWaitFiveSecondsThenResourceBusyAndTheLoadCommitsUnaffected() throws Exception {
        String token = login("x13-a@example.com");
        long userId = userId("x13-a@example.com");
        long ledgerBefore = ledgerVersion(userId);
        long importId = startPausedLoad(token);

        long started = System.nanoTime();
        CompletableFuture<Res> logout = logoutAllAsync(token);
        awaitWaiterBlockedByLoader();                          // 실제 잠금 경합: 로그아웃 세션이 적재 트랜잭션 pid에 막힘
        Res busy = logout.get(30, TimeUnit.SECONDS);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).as(busy.body()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.json().get("traceId").asString()).isEqualTo("trace-x13-contention");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);
        assertThat(column("token_version", userId)).isZero();                     // 전체 롤백
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);   // 기존 JWT 유효
        assertThat(txCount(userId)).isZero();                                     // 적재는 아직 커밋 전

        release.countDown();
        assertThat(loader.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        assertLoadCommittedConsistently(userId, importId, ledgerBefore);         // 적재는 영향 없이 커밋
        assertThat(column("token_version", userId)).isZero();

        // 잠금이 풀린 뒤에는 정상 처리: token_version + 1, 기존 JWT 401, 원장·Outbox 불변
        assertThat(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token)).status()).isEqualTo(204);
        assertThat(column("token_version", userId)).isEqualTo(1L);
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(401);
        assertLoadCommittedConsistently(userId, importId, ledgerBefore);
    }

    @Test
    void logoutAllWaitingBehindTheCsvLoadSucceedsOnceTheLoadCommitsWithinTheTimeout() throws Exception {
        String token = login("x13-b@example.com");
        long userId = userId("x13-b@example.com");
        long ledgerBefore = ledgerVersion(userId);
        long importId = startPausedLoad(token);

        CompletableFuture<Res> logout = logoutAllAsync(token);
        awaitWaiterBlockedByLoader();
        assertThat(logout).isNotDone();
        release.countDown();                                   // 5초 전에 적재 커밋 → 대기 중이던 로그아웃이 이어서 잠금을 얻는다
        assertThat(loader.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        Res ok = logout.get(30, TimeUnit.SECONDS);

        assertThat(ok.status()).as(ok.body()).isEqualTo(204);
        assertThat(column("token_version", userId)).isEqualTo(1L);
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(401);   // 기존 JWT 무효
        assertLoadCommittedConsistently(userId, importId, ledgerBefore);         // 적재 결과·ledger_version·Outbox 정합
        assertThat(column("analysis_version", userId)).isZero();
    }

    @Test
    void realPostgresLockContentionRaisesSqlstate55P03AndOnlyThatIsClassifiedAsLockNotAvailable() throws Exception {
        String token = login("x13-c@example.com");
        long userId = userId("x13-c@example.com");
        String sessionLockTimeoutBefore = jdbcTemplate.queryForObject("SHOW lock_timeout", String.class);
        startPausedLoad(token);

        // (1) 순수 JDBC: PostgreSQL이 실제로 돌려준 SQLSTATE (애플리케이션 변환 전)
        SQLException raw;
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL lock_timeout = '300ms'");
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                ps.setLong(1, userId);
                raw = (SQLException) catchThrowable(ps::executeQuery);
            } finally {
                c.rollback();
            }
        }
        assertThat((Throwable) raw).isNotNull();
        assertThat(raw.getSQLState()).isEqualTo("55P03");
        assertThat(AccountLockTimeout.isLockNotAvailable(raw)).isTrue();

        // (2) Spring JdbcTemplate·트랜잭션을 거친 예외: 변환된 예외의 원인 사슬에 같은 55P03이 있고 운영 판정 함수가 그것만 잡는다
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Throwable translated = catchThrowable(() -> tx.executeWithoutResult(s -> {
            jdbcTemplate.execute("SET LOCAL lock_timeout = '300ms'");
            jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", Long.class, userId);
        }));
        assertThat(translated).isNotNull();
        assertThat(AccountLockTimeout.isLockNotAvailable(translated)).isTrue();
        AtomicReference<String> state = new AtomicReference<>();
        for (Throwable t = translated; t != null; t = t.getCause()) {
            if (t instanceof SQLException s) {
                state.set(s.getSQLState());
            }
        }
        assertThat(state.get()).isEqualTo("55P03");

        // (3) 55P03이 아닌 실제 SQL 오류는 잠금 대기 초과로 판정되지 않는다 (22012 division_by_zero)
        Throwable other = catchThrowable(() -> tx.executeWithoutResult(s ->
                jdbcTemplate.queryForObject("SELECT 1 / 0", Integer.class)));
        assertThat(other).isNotNull();
        assertThat(AccountLockTimeout.isLockNotAvailable(other)).isFalse();

        // 잠금 대기 초과는 시도한 트랜잭션만 끝내고, 잠금을 쥔 적재 트랜잭션은 그대로다
        assertThat(jdbcTemplate.queryForObject("SELECT state FROM pg_stat_activity WHERE pid = ?", String.class,
                LOADER_PID.get())).startsWith("idle in transaction");
        assertThat(column("token_version", userId)).isZero();
        release.countDown();
        assertThat(loader.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(txCount(userId)).isEqualTo(3);
        // 세션 기본값은 바뀌지 않았다 (SET LOCAL은 트랜잭션 범위)
        assertThat(jdbcTemplate.queryForObject("SHOW lock_timeout", String.class)).isEqualTo(sessionLockTimeoutBefore);
    }
}
