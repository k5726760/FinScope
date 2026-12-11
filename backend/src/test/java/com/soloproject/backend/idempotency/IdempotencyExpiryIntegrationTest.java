package com.soloproject.backend.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.ledger.domain.RowFingerprintGenerator;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * 멱등성 키 24시간 만료 (SPEC §2.4, SCHEMA §4, 2026-11-24 확정 정책).
 * 만료 = expires_at ≤ 현재 시각(앱 Clock). 만료 키는 정리 배치와 무관하게 신규 키로 취급하며, 원자적 UPSERT로 재사용한다.
 */
@Import(MutableClock.Config.class)
class IdempotencyExpiryIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/transactions";
    private static final String EMAIL = "owner@example.com";
    private static final String PASSWORD = "Passw0rd!demo";

    @Autowired
    private MutableClock clock;

    @Autowired
    private IdempotencyStore store;

    @MockitoSpyBean
    private OutboxEventRecorder recorder;

    private long userId;
    private Instant t0;

    @BeforeEach
    void setUp() {
        Mockito.reset((OutboxEventRecorder) AopTestUtils.getUltimateTargetObject(recorder));
        t0 = Instant.parse("2026-11-24T00:00:00.000001Z");
        clock.set(t0);
        postJson("/api/v1/auth/signup", signupJson(EMAIL, PASSWORD));
        userId = jdbcTemplate.queryForObject("SELECT id FROM users", Long.class);
        markEmailVerified(userId);   // X6: 금융 API(수동 거래) 사용 준비
    }

    /** 시각을 옮기면 기존 JWT(60분)도 만료되므로 그때마다 다시 로그인한다 */
    private String token() {
        return postJson("/api/v1/auth/login", signupJson(EMAIL, PASSWORD)).json().get("accessToken").asString();
    }

    private static String cash(long amount) {
        return json("transactedOn", "2019-09-28", "description", "현금", "amount", amount, "txType", "EXPENSE",
                "category", "Groceries");
    }

    private Res create(String key, long amount) {
        return postJson(PATH, cash(amount), "Authorization", bearer(token()), "Idempotency-Key", key);
    }

    private long id(Res r) {
        return r.json().get("transaction").get("id").asLong();
    }

    private int count(String sql) {
        return jdbcTemplate.queryForObject(sql, Integer.class);
    }

    private Instant keyCreatedAt(String key) {
        return jdbcTemplate.queryForObject("SELECT created_at FROM idempotency_keys WHERE idem_key = ?",
                Timestamp.class, key).toInstant();
    }

    private long ledger() {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users", Long.class);
    }

    // ------------------------------------------------------------------ 경계

    @Test
    void keyIsActiveUntilJustBefore24HoursAndExpiredExactlyAt24Hours() {
        long first = id(create("k", 1_000));
        assertThat(keyCreatedAt("k")).isEqualTo(t0);
        assertThat(jdbcTemplate.queryForObject("SELECT expires_at FROM idempotency_keys", Timestamp.class).toInstant())
                .isEqualTo(t0.plus(Duration.ofHours(24)));

        // 만료 직전(24시간 − 1µs): 같은 요청은 저장된 응답, 다른 요청은 409
        clock.set(t0.plus(Duration.ofHours(24)).minusNanos(1_000));
        Res replay = create("k", 1_000);
        assertThat(replay.status()).isEqualTo(201);
        assertThat(id(replay)).isEqualTo(first);
        assertThat(create("k", 2_000).status()).isEqualTo(409);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(1);
        assertThat(keyCreatedAt("k")).isEqualTo(t0);

        // 정확히 24시간(expires_at = now): 만료 → 신규 키로 처리, 새 거래·새 생성 시각·새 유효기간
        Instant t24 = t0.plus(Duration.ofHours(24));
        clock.set(t24);
        Res reused = create("k", 2_000);
        assertThat(reused.status()).isEqualTo(201);
        long second = id(reused);
        assertThat(second).isNotEqualTo(first);
        assertThat(reused.json().get("transaction").get("amount").asLong()).isEqualTo(2_000);
        assertThat(keyCreatedAt("k")).isEqualTo(t24);
        assertThat(jdbcTemplate.queryForObject("SELECT expires_at FROM idempotency_keys", Timestamp.class).toInstant())
                .isEqualTo(t24.plus(Duration.ofHours(24)));
        assertThat(jdbcTemplate.queryForObject("SELECT (response_body->'transaction'->>'id')::bigint FROM idempotency_keys",
                Long.class)).isEqualTo(second);
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isEqualTo(1);

        // fingerprint: 각 거래는 자기 키 생성 시각으로 계산되어 서로 다르다
        assertThat(jdbcTemplate.queryForObject("SELECT row_fingerprint FROM transactions WHERE id = ?", String.class, first))
                .isEqualTo(RowFingerprintGenerator.manual(userId, "k", t0));
        assertThat(jdbcTemplate.queryForObject("SELECT row_fingerprint FROM transactions WHERE id = ?", String.class, second))
                .isEqualTo(RowFingerprintGenerator.manual(userId, "k", t24));
        assertThat(ledger()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(2);

        // 재사용된 키의 새 유효기간 안 재전송 → 두 번째 거래의 저장된 응답
        clock.advance(Duration.ofHours(23));
        assertThat(id(create("k", 2_000))).isEqualTo(second);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2);
    }

    @Test
    void wellAfterExpiryTheKeyIsNewEvenIfCleanupNeverRan() {
        long first = id(create("k", 1_000));
        clock.advance(Duration.ofDays(3));
        Res res = create("k", 1_000); // 같은 내용이라도 만료 후라면 새 요청
        assertThat(res.status()).isEqualTo(201);
        assertThat(id(res)).isNotEqualTo(first);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 동시성

    @Test
    void concurrentRequestsWithSameExpiredKeyStoreExactlyOneNewTransaction() {
        create("k", 1_000);
        clock.advance(Duration.ofHours(25));
        String tok = token();

        List<Res> results = concurrently(6, i ->
                postJson(PATH, cash(5_000), "Authorization", bearer(tok), "Idempotency-Key", "k"));

        assertThat(results).extracting(Res::status).containsOnly(201);
        assertThat(results).extracting(this::id).containsOnly(id(results.get(0)));
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM transactions WHERE amount_krw = 5000")).isEqualTo(1);
        assertThat(ledger()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 롤백

    @Test
    void failedReuseRollsBackKeyReplacementAndStoresNothing() {
        long first = id(create("k", 1_000));
        String oldBody = jdbcTemplate.queryForObject("SELECT response_body::text FROM idempotency_keys", String.class);
        clock.advance(Duration.ofHours(30));
        doThrow(new IllegalStateException("simulated outbox failure"))
                .when((OutboxEventRecorder) AopTestUtils.getUltimateTargetObject(recorder))
                .record(anyLong(), anyString(), anyLong(), any(), any());

        assertThat(create("k", 2_000).status()).isEqualTo(500);

        // 만료 키 교체도 함께 롤백: 이전 생성 시각·응답 그대로, 새 거래·이벤트·버전 없음
        assertThat(keyCreatedAt("k")).isEqualTo(t0);
        assertThat(jdbcTemplate.queryForObject("SELECT response_body::text FROM idempotency_keys", String.class))
                .isEqualTo(oldBody);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(1);
        assertThat(ledger()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(1);

        Mockito.reset((OutboxEventRecorder) AopTestUtils.getUltimateTargetObject(recorder));
        Res retry = create("k", 2_000);
        assertThat(retry.status()).isEqualTo(201);
        assertThat(id(retry)).isNotEqualTo(first);
    }

    // ------------------------------------------------------------------ 정리 배치

    @Test
    void cleanupDeletesOnlyExpiredKeysAtOrBeforeNow() {
        create("old", 1_000);                              // t0 생성 → t0+24h 만료
        clock.advance(Duration.ofHours(1));
        create("newer", 1_000);                            // t0+1h 생성 → t0+25h 만료

        clock.set(t0.plus(Duration.ofHours(24)).minusNanos(1_000));
        assertThat(store.purgeAllExpired(100)).isZero();  // 만료 직전: 아무것도 지우지 않음

        clock.set(t0.plus(Duration.ofHours(24)));          // 정확히 24h: old만 만료
        assertThat(store.purgeAllExpired(100)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT idem_key FROM idempotency_keys", String.class))
                .containsExactly("newer");
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2); // 거래는 지우지 않는다
    }

    @Test
    void cleanupProcessesInBatches() {
        for (int i = 0; i < 5; i++) {
            create("k" + i, 1_000 + i);
        }
        clock.advance(Duration.ofDays(2));
        assertThat(store.purgeExpired(2)).isEqualTo(2);
        assertThat(store.purgeAllExpired(2)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isZero();
    }

    @Test
    void cleanupDoesNotDeleteUncommittedNewKey() throws Exception {
        clock.advance(Duration.ofDays(2));
        try (Connection c = testConnection()) {
            c.setAutoCommit(false);
            insertKeyRow(c, "in-flight", clock.instant().minus(Duration.ofDays(2)));  // 이미 만료된 값으로 넣어도
            assertThat(store.purgeAllExpired(100)).isZero();                          // 커밋 전이라 보이지 않음
            c.commit();
        }
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE idem_key = 'in-flight'")).isEqualTo(1);
    }

    @Test
    void cleanupSkipsExpiredKeyThatIsBeingReusedAndKeepsItAfterCommit() throws Exception {
        create("k", 1_000);
        clock.advance(Duration.ofHours(30));
        Instant reuseAt = clock.instant();
        try (Connection c = testConnection()) {
            c.setAutoCommit(false);
            // 다른 트랜잭션이 만료 키를 재사용(UPSERT)하는 중
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, expires_at)
                    VALUES (?, 'k', ?, ?, ?)
                    ON CONFLICT (user_id, idem_key) DO UPDATE SET request_hash = EXCLUDED.request_hash,
                        response_status = NULL, response_body = NULL, created_at = EXCLUDED.created_at,
                        expires_at = EXCLUDED.expires_at
                     WHERE idempotency_keys.expires_at <= ?
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, "h".repeat(64));
                ps.setTimestamp(3, Timestamp.from(reuseAt));
                ps.setTimestamp(4, Timestamp.from(reuseAt.plus(Duration.ofHours(24))));
                ps.setTimestamp(5, Timestamp.from(reuseAt));
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThat(store.purgeAllExpired(100)).isZero();  // 잠긴 행은 건너뜀(기다리지 않음)
            c.commit();
        }
        assertThat(keyCreatedAt("k")).isEqualTo(reuseAt);
        assertThat(store.purgeAllExpired(100)).isZero();      // 새 유효기간이라 이후에도 지우지 않음
    }

    @Test
    void requestWaitsForInFlightCleanupAndThenTreatsKeyAsNew() throws Exception {
        long first = id(create("k", 1_000));
        clock.advance(Duration.ofHours(30));
        String tok = token();
        try (Connection c = testConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM idempotency_keys WHERE user_id = ? AND idem_key = 'k' AND expires_at <= ?")) {
                ps.setLong(1, userId);
                ps.setTimestamp(2, Timestamp.from(clock.instant()));
                assertThat(ps.executeUpdate()).isEqualTo(1);       // 정리 배치가 지우는 중(미커밋)
            }
            CompletableFuture<Res> request = CompletableFuture.supplyAsync(() ->
                    postJson(PATH, cash(2_000), "Authorization", bearer(tok), "Idempotency-Key", "k"));
            Thread.sleep(500);
            assertThat(request).isNotDone();                        // 키 행 잠금을 기다린다
            c.commit();
            Res res = request.get(10, TimeUnit.SECONDS);
            assertThat(res.status()).isEqualTo(201);
            assertThat(id(res)).isNotEqualTo(first);
        }
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 이전 식과의 호환성

    @Test
    void legacyFingerprintRowsCoexistWithNewFormulaAndExpiredLegacyKeyCanBeReused() {
        // 변경 전 식으로 저장된 수동 거래와 그 키(만료된 상태)를 직접 넣는다
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, expense_type, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2019-09-01', '현금', '현금', 1000, 'EXPENSE', 'Groceries', 'UNCLASSIFIED', ?)
                """, userId, RowFingerprintGenerator.legacyManual(userId, "legacy"));
        jdbcTemplate.update("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body,
                    created_at, expires_at)
                VALUES (?, 'legacy', ?, 201, '{"transaction":{"id":1}}', ?, ?)
                """, userId, "0".repeat(64), Timestamp.from(t0.minus(Duration.ofDays(2))),
                Timestamp.from(t0.minus(Duration.ofDays(1))));

        Res res = create("legacy", 1_000);

        assertThat(res.status()).isEqualTo(201);
        assertThat(count("SELECT count(*) FROM transactions")).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT row_fingerprint FROM transactions ORDER BY id", String.class))
                .containsExactly(RowFingerprintGenerator.legacyManual(userId, "legacy"),
                        RowFingerprintGenerator.manual(userId, "legacy", t0));
    }

    // ================================================================== 배치 한도 회귀 (2026-11-27 P2 결함 수정)

    private void key(long user, String key, Instant expiresAt) {
        jdbcTemplate.update("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)""", user, key, "h".repeat(64), Timestamp.from(expiresAt.minus(Duration.ofHours(24))),
                Timestamp.from(expiresAt));
    }

    private List<String> keys(long user) {
        return jdbcTemplate.queryForList("SELECT idem_key FROM idempotency_keys WHERE user_id = ? ORDER BY idem_key",
                String.class, user);
    }

    /**
     * 예전 SQL(IN + LIMIT 서브쿼리)은 실행 계획이 Nested Loop Semi Join이면 LIMIT이 바깥 행마다 다시 실행되어 첫 호출에서 5건을
     * 지웠다. 삭제 후보를 MATERIALIZED CTE로 한 번만 고르므로 호출마다 batchSize 이하, 만료 시각 순서로 지운다.
     */
    @Test
    void eachPurgeDeletesAtMostBatchSizeOldestFirstAndNeverUnexpiredOrOtherUsersKeys() {
        long other = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('other@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        Instant now = clock.instant();
        for (int i = 1; i <= 4; i++) {
            key(userId, "e" + i, now.minus(Duration.ofMinutes(10 - i)));   // 만료 (e1이 가장 오래됨)
        }
        key(userId, "e5", now);                                           // 정확히 지금: 만료 (기존 정책 expires_at <= now)
        key(userId, "live", now.plusNanos(1_000));                        // 1µs 뒤: 유효
        key(other, "e1", now.plus(Duration.ofHours(1)));                  // 같은 idem_key, 다른 사용자, 유효

        assertThat(store.purgeExpired(2)).isEqualTo(2);
        assertThat(keys(userId)).containsExactly("e3", "e4", "e5", "live");   // 가장 오래된 둘
        assertThat(store.purgeExpired(2)).isEqualTo(2);
        assertThat(store.purgeExpired(2)).isEqualTo(1);
        assertThat(store.purgeExpired(2)).isZero();
        assertThat(keys(userId)).containsExactly("live");
        assertThat(keys(other)).containsExactly("e1");                    // 복합 키가 다른 행은 지우지 않는다

        clock.advance(Duration.ofHours(2));
        assertThat(store.purgeExpired(1)).isEqualTo(1);
        assertThat(store.purgeExpired(1)).isEqualTo(1);
        assertThat(store.purgeExpired(1)).isZero();
    }

    @Test
    void lockedExpiredKeysAreSkippedWithoutWaitingAndCleanedAfterRelease() throws Exception {
        Instant now = clock.instant();
        key(userId, "a", now.minus(Duration.ofMinutes(3)));
        key(userId, "b", now.minus(Duration.ofMinutes(2)));
        key(userId, "c", now.minus(Duration.ofMinutes(1)));
        try (Connection c = testConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM idempotency_keys WHERE user_id = ? AND idem_key = 'a' FOR UPDATE")) {
                ps.setLong(1, userId);
                ps.executeQuery();
            }
            long started = System.nanoTime();
            assertThat(store.purgeExpired(1)).isEqualTo(1);               // 가장 오래된 a는 잠겨 있어 b를 지운다
            assertThat(store.purgeExpired(10)).isEqualTo(1);              // c만 (a는 건너뜀)
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));   // 기다리지 않음
            assertThat(keys(userId)).containsExactly("a");
            c.rollback();
        }
        assertThat(store.purgeExpired(10)).isEqualTo(1);                  // 잠금이 풀리면 정리된다
        assertThat(keys(userId)).isEmpty();
    }

    @Test
    void purgeAllExpiredLoopsInBatchesUntilAShortBatch() {
        Instant now = clock.instant();
        for (int i = 0; i < 7; i++) {
            key(userId, "x" + i, now.minus(Duration.ofSeconds(10 + i)));
        }
        key(userId, "live", now.plus(Duration.ofHours(1)));
        assertThat(store.purgeAllExpired(3)).isEqualTo(7);                // 3 + 3 + 1
        assertThat(keys(userId)).containsExactly("live");
        assertThat(store.purgeAllExpired(3)).isZero();
    }

    private Connection testConnection() throws Exception {
        return DriverManager.getConnection(TEST_DB.url(), TEST_DB.username(), TEST_DB.password());
    }

    private void insertKeyRow(Connection c, String key, Instant createdAt) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, userId);
            ps.setString(2, key);
            ps.setString(3, "h".repeat(64));
            ps.setTimestamp(4, Timestamp.from(createdAt));
            ps.setTimestamp(5, Timestamp.from(createdAt.plus(Duration.ofHours(24))));
            ps.executeUpdate();
        }
    }
}
