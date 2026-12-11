package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * users 행 잠금 교착 회귀 테스트 (2026-11-25, AGENTS §2 "users 잠금 강도", SPEC §3.0 "FK가 거는 users 잠금").
 * <p>
 * <b>겹침 보장</b>: 각 라운드에서 테스트가 먼저 별도 연결로 users 행을 FOR NO KEY UPDATE로 잡는다(게이트). 이 잠금은
 * ⓪의 FK FOR KEY SHARE와 충돌하지 않으므로 요청들은 ⓪을 마친 뒤 ①에서 모두 멈춘다. pg_stat_activity로 대기 중인
 * 세션 수를 확인한 다음 게이트를 풀어, 요청들이 같은 순간에 ① 잠금을 다툰다. 예전 FOR UPDATE 코드라면 여기서 교착이 난다.
 * <p>
 * <b>판정 구분</b>: 교착이 아예 없었는지(DeadlockRetry 재시도 0회 + pg_stat_database.deadlocks 변화 0)와
 * 재시도 덕분에 성공했는지(재시도 &gt; 0)를 따로 확인한다. 이 테스트는 앞의 경우만 통과로 본다.
 * 테스트 전용 DB만 쓰고, @Transactional 롤백 테스트를 쓰지 않는다.
 */
@Import(MutableClock.Config.class)
class UserLockConcurrencyIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!demo";
    private static final int ROUNDS = 10;

    @Autowired
    private DeadlockRetry deadlockRetry;

    @Autowired
    private ImportWorker worker;

    @Autowired
    private MutableClock clock;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private long retriesBefore;
    private long exhaustedBefore;
    private long deadlocksBefore;

    @BeforeEach
    void baseline() throws InterruptedException {
        clock.set(Instant.parse("2026-11-25T03:00:00Z"));
        Thread.sleep(1500);   // 이전 테스트 세션의 통계가 반영될 시간 (pg_stat 지연 반영)
        retriesBefore = deadlockRetry.retryCount();
        exhaustedBefore = deadlockRetry.exhaustedCount();
        deadlocksBefore = dbDeadlocks();
    }

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    // ------------------------------------------------------------------ 도구

    private long dbDeadlocks() {
        return jdbcTemplate.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                Long.class);
    }

    private void assertNoDeadlockAtAll() throws InterruptedException {
        assertThat(deadlockRetry.retryCount() - retriesBefore).as("DeadlockRetry 재시도(40P01) 횟수").isZero();
        assertThat(deadlockRetry.exhaustedCount() - exhaustedBefore).as("재시도 후 실패 횟수").isZero();
        Thread.sleep(1500);
        assertThat(dbDeadlocks() - deadlocksBefore).as("pg_stat_database.deadlocks 증가").isZero();
    }

    private long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long ledgerVersion(long userId) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
    }

    private int events(long userId, String type) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND event_type = ?",
                Integer.class, userId, type);
    }

    private Res create(String token, String key, String description) {
        return postJson("/api/v1/me/transactions", json("transactedOn", "2026-11-01", "description", description,
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"), "Authorization", bearer(token),
                "Idempotency-Key", key);
    }

    private long version(String token, long txId) {
        return get("/api/v1/me/transactions/" + txId, "Authorization", bearer(token)).json().get("version").asLong();
    }

    /** users 행을 FOR NO KEY UPDATE로 쥐고 있는 별도 트랜잭션 (⓪의 FK KEY SHARE는 통과시키고 ①에서 멈추게 한다) */
    private final class Gate implements AutoCloseable {
        private final Connection c;
        private final int pid;

        Gate(long userId) throws SQLException {
            c = dataSource.getConnection();
            TestDatabaseGuard.verifyConnection(c);
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                ps.setLong(1, userId);
                ps.executeQuery().close();
            }
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT pg_backend_pid()")) {
                rs.next();
                pid = rs.getInt(1);
            }
        }

        /** 다른 세션 n개 이상이 잠금을 기다릴 때까지 (최대 15초) */
        void awaitLockWaiters(int n) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                Integer waiting = jdbcTemplate.queryForObject("SELECT count(*)::int FROM pg_stat_activity "
                        + "WHERE datname = current_database() AND usename = current_user AND wait_event_type = 'Lock' "
                        + "AND pid <> ?", Integer.class, pid);
                if (waiting != null && waiting >= n) {
                    return;
                }
                Thread.sleep(20);
            }
            fail("expected " + n + " sessions waiting on the users lock");
        }

        @Override
        public void close() throws SQLException {
            c.commit();
            c.close();
        }
    }

    /** 게이트를 잡은 채 작업들을 시작하고, waiters개가 잠금을 기다리는 것을 확인한 뒤 게이트를 풀고 결과를 모은다 */
    private <T> List<T> overlapped(long userId, int waiters, List<Callable<T>> tasks) throws Exception {
        List<Future<T>> futures = new ArrayList<>();
        try (Gate gate = new Gate(userId)) {
            for (Callable<T> t : tasks) {
                futures.add(pool.submit(t));
            }
            gate.awaitLockWaiters(waiters);
        }
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        return results;
    }

    // ------------------------------------------------------------------ 근거: PostgreSQL 잠금 호환성

    /**
     * 같은 users 행에 FOR KEY SHARE(FK INSERT)를 쥔 두 트랜잭션이 FOR UPDATE로 승격하면 PostgreSQL이 교착(40P01)으로 한쪽을 끊고,
     * FOR NO KEY UPDATE로 승격하면 교착 없이 차례로 끝난다. 이 테스트가 앱 코드의 잠금 강도 선택 근거다.
     */
    @Test
    void keyShareUpgradeDeadlocksWithForUpdateButNotWithForNoKeyUpdate() throws Exception {
        signupVerifiedAndLogin("basis@example.com", PASSWORD);
        long userId = userId("basis@example.com");
        assertThat(upgradeRace(userId, "FOR UPDATE")).as("FOR UPDATE 승격").containsExactlyInAnyOrder("OK", "40P01");
        assertThat(upgradeRace(userId, "FOR NO KEY UPDATE")).as("FOR NO KEY UPDATE 승격").containsExactly("OK", "OK");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Long.class)).isZero();  // 모두 롤백
        Thread.sleep(1500);
        deadlocksBefore = dbDeadlocks();   // 이 테스트는 의도적으로 교착을 1건 만든다
    }

    private List<String> upgradeRace(long userId, String lockClause) throws Exception {
        Connection a = dataSource.getConnection();
        Connection b = dataSource.getConnection();
        try {
            for (Connection c : List.of(a, b)) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO idempotency_keys (user_id, idem_key, "
                        + "request_hash, created_at, expires_at) VALUES (?, ?, 'h', now(), now() + interval '1 day')")) {
                    ps.setLong(1, userId);
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.executeUpdate();                                  // FK → users FOR KEY SHARE
                }
            }
            String sql = "SELECT id FROM users WHERE id = " + userId + " " + lockClause;
            Future<String> fa = pool.submit(() -> lockAndFinish(a, sql));
            Thread.sleep(300);                                           // a가 먼저 승격을 시도해 b를 기다리게 한다
            String rb = lockAndFinish(b, sql);
            String ra = fa.get(30, TimeUnit.SECONDS);
            return List.of(ra, rb);
        } finally {
            a.close();
            b.close();
        }
    }

    private static String lockAndFinish(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.executeQuery(sql).close();
            c.rollback();
            return "OK";
        } catch (SQLException e) {
            try {
                c.rollback();
            } catch (SQLException ignored) {
                // 이미 중단된 트랜잭션
            }
            return e.getSQLState();
        }
    }

    // ------------------------------------------------------------------ P2: 같은 사용자의 수동 등록 동시 요청

    @Test
    void sameUserManualCreatesWithDifferentKeysNeverDeadlock() throws Exception {
        String token = signupVerifiedAndLogin("create@example.com", PASSWORD);
        long userId = userId("create@example.com");
        for (int round = 0; round < ROUNDS; round++) {
            int r = round;
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                int idx = i;
                tasks.add(() -> create(token, UUID.randomUUID().toString(), "현금" + r + "_" + idx).status());
            }
            assertThat(overlapped(userId, 3, tasks)).as("round " + r).containsOnly(201);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(DISTINCT description) FROM transactions WHERE user_id = ?",
                Integer.class, userId)).isEqualTo(ROUNDS * 3);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ?", Integer.class,
                userId)).isEqualTo(ROUNDS * 3);
        assertThat(ledgerVersion(userId)).isEqualTo(ROUNDS * 3);
        assertThat(events(userId, "ClassificationRequested")).isEqualTo(ROUNDS * 3);
        assertNoDeadlockAtAll();
    }

    @Test
    void sameKeyConcurrentCreatesStillReturnOneStoredResponse() throws Exception {
        String token = signupVerifiedAndLogin("samekey@example.com", PASSWORD);
        long userId = userId("samekey@example.com");
        String key = UUID.randomUUID().toString();
        List<Callable<Res>> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tasks.add(() -> create(token, key, "같은 키"));
        }
        // 첫 요청은 ①에서, 나머지 둘은 ⓪ 키 행에서 첫 트랜잭션을 기다린다
        List<Res> results = overlapped(userId, 3, tasks);
        assertThat(results).extracting(Res::status).containsOnly(201);
        assertThat(results).extracting(x -> x.json().get("transaction").get("id").asLong()).containsOnly(
                results.getFirst().json().get("transaction").get("id").asLong());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ?", Integer.class,
                userId)).isEqualTo(1);
        assertThat(ledgerVersion(userId)).isEqualTo(1);
        assertThat(events(userId, "ClassificationRequested")).isEqualTo(1);
        assertNoDeadlockAtAll();
    }

    // ------------------------------------------------------------------ P2: 프로필 수정 ↔ 수동 등록·수정·삭제

    @Test
    void profileUpdateAndManualCreatePatchDeleteOverlapWithoutDeadlock() throws Exception {
        String token = signupVerifiedAndLogin("mix@example.com", PASSWORD);
        long userId = userId("mix@example.com");
        assertThat(putJson("/api/v1/me/financial-profile", profile(1_000_000), "Authorization", bearer(token)).status())
                .isEqualTo(201);
        long editId = create(token, UUID.randomUUID().toString(), "수정 대상").json().get("transaction").get("id").asLong();
        List<Long> deleteIds = new ArrayList<>();
        for (int i = 0; i < ROUNDS; i++) {
            deleteIds.add(create(token, UUID.randomUUID().toString(), "삭제 대상" + i).json().get("transaction").get("id")
                    .asLong());
        }
        long ledgerStart = ledgerVersion(userId);
        int forecastStart = events(userId, "ForecastRequested");
        int classifyStart = events(userId, "ClassificationRequested");
        int anomalyStart = events(userId, "AnomalyCheckRequested");

        for (int round = 0; round < ROUNDS; round++) {
            int r = round;
            String profileTag = get("/api/v1/me/financial-profile", "Authorization", bearer(token)).header("ETag");
            long txVersion = version(token, editId);
            List<Callable<Integer>> tasks = List.of(
                    () -> putJson("/api/v1/me/financial-profile", profile(2_000_000 + r), "Authorization", bearer(token),
                            "If-Match", profileTag).status(),
                    () -> create(token, UUID.randomUUID().toString(), "등록" + r).status(),
                    () -> patchJson("/api/v1/me/transactions/" + editId, json("amount", 5000 + r), "Authorization",
                            bearer(token), "If-Match", "\"" + txVersion + "\"").status(),
                    () -> delete("/api/v1/me/transactions/" + deleteIds.get(r), "Authorization", bearer(token)).status());
            assertThat(overlapped(userId, 4, tasks)).as("round " + r).containsExactly(200, 201, 200, 204);
        }
        assertThat(ledgerVersion(userId)).isEqualTo(ledgerStart + ROUNDS * 3L);       // 등록·수정·삭제
        assertThat(events(userId, "ForecastRequested")).isEqualTo(forecastStart + ROUNDS);
        // P5 N1·D5: 삭제도 ClassificationRequested (등록·수정·삭제 = 라운드당 3), 삭제의 AnomalyCheckRequested는 없음
        assertThat(events(userId, "ClassificationRequested")).isEqualTo(classifyStart + ROUNDS * 3);
        assertThat(events(userId, "AnomalyCheckRequested")).isEqualTo(anomalyStart);
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class,
                userId)).isEqualTo(ROUNDS);
        assertNoDeadlockAtAll();
    }

    private static String profile(long balance) {
        return json("currentBalance", balance, "balanceAsOf", "2026-11-01", "payCycle", "MONTHLY", "payAmount", 3_000_000,
                "payday", 25, "payAnchorDate", null, "targetSavings", 0);
    }

    // ------------------------------------------------------------------ P3 CSV 적재 ↔ P2 수동 등록·수정

    @Test
    void csvLoadAndManualWritesOverlapWithoutDeadlock() throws Exception {
        String token = signupVerifiedAndLogin("csv@example.com", PASSWORD);
        long userId = userId("csv@example.com");
        long editId = create(token, UUID.randomUUID().toString(), "수정 대상").json().get("transaction").get("id").asLong();
        for (int round = 0; round < 5; round++) {
            StringBuilder csv = new StringBuilder("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n");
            for (int i = 0; i < 300; i++) {
                csv.append("2026-10-").append(String.format("%02d", i % 28 + 1)).append(",카드A,가맹점").append(round)
                        .append('_').append(i).append(",1000,주유소,N\n");
            }
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("sourceType", "DOMESTIC_CARD");
            assertThat(postMultipart("/api/v1/me/imports", "r.csv", csv.toString().getBytes(StandardCharsets.UTF_8),
                    fields, "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString()).status())
                    .isEqualTo(202);
            long txVersion = version(token, editId);
            int r = round;
            List<Callable<Integer>> tasks = List.of(
                    () -> {
                        worker.drain();
                        return 0;
                    },
                    () -> create(token, UUID.randomUUID().toString(), "현금" + r).status(),
                    () -> patchJson("/api/v1/me/transactions/" + editId, json("amount", 7000 + r), "Authorization",
                            bearer(token), "If-Match", "\"" + txVersion + "\"").status());
            assertThat(overlapped(userId, 3, tasks)).as("round " + r).containsExactly(0, 201, 200);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches WHERE status = 'COMPLETED' "
                + "AND attempt_count = 1", Long.class)).isEqualTo(5);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ?", Integer.class,
                userId)).isEqualTo(1 + 5 * 300 + 5);
        assertThat(ledgerVersion(userId)).isEqualTo(1 + 5 * 3);
        assertNoDeadlockAtAll();
    }

    // ------------------------------------------------------------------ 낙관적 락·소유권 정책 유지

    @Test
    void optimisticLockAndOwnershipStillHoldUnderOverlap() throws Exception {
        String owner = signupVerifiedAndLogin("owner@example.com", PASSWORD);
        String other = signupVerifiedAndLogin("other@example.com", PASSWORD);
        long ownerId = userId("owner@example.com");
        long txId = create(owner, UUID.randomUUID().toString(), "원본").json().get("transaction").get("id").asLong();
        long v = version(owner, txId);
        List<Callable<Res>> tasks = List.of(
                () -> patchJson("/api/v1/me/transactions/" + txId, json("amount", 1111), "Authorization", bearer(owner),
                        "If-Match", "\"" + v + "\""),
                () -> patchJson("/api/v1/me/transactions/" + txId, json("amount", 2222), "Authorization", bearer(owner),
                        "If-Match", "\"" + v + "\""));
        List<Res> results = overlapped(ownerId, 2, tasks);
        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(200, 409);
        Res lost = results.stream().filter(x -> x.status() == 409).findFirst().orElseThrow();
        assertThat(lost.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        long winnerAmount = results.stream().filter(x -> x.status() == 200).findFirst().orElseThrow().json()
                .get("amount").asLong();
        assertThat(jdbcTemplate.queryForObject("SELECT amount_krw FROM transactions WHERE id = ?", Long.class, txId))
                .isEqualTo(winnerAmount);

        Res foreign = patchJson("/api/v1/me/transactions/" + txId, json("amount", 9), "Authorization", bearer(other),
                "If-Match", "\"" + version(owner, txId) + "\"");
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(delete("/api/v1/me/transactions/" + txId, "Authorization", bearer(other)).status()).isEqualTo(404);
        assertThat(jdbcTemplate.queryForObject("SELECT amount_krw FROM transactions WHERE id = ?", Long.class, txId))
                .isEqualTo(winnerAmount);
        assertNoDeadlockAtAll();
    }
}
