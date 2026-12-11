package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 교착 상태 1회 재시도 통합 테스트 (AGENTS §2). 테스트 전용 DB만 사용.
 * <ul>
 *   <li>모의 오류: outbox 기록 단계에서 40P01 예외를 던지게 해 재시도 경로를 정확히 통제한다.</li>
 *   <li>실제 교착: 테스트용 별도 연결이 잠금 순서를 일부러 거꾸로(transactions → users) 잡아 PostgreSQL이 deadlock을 감지하게 한다.</li>
 * </ul>
 */
class DeadlockRetryIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/transactions";

    @MockitoSpyBean
    private OutboxEventRecorder recorder;

    @Autowired
    private DeadlockRetry deadlockRetry;

    private String token;
    private long userId;

    private OutboxEventRecorder spy() {
        return AopTestUtils.getUltimateTargetObject(recorder);
    }

    @BeforeEach
    void setUp() {
        Mockito.reset(spy());
        token = signupVerifiedAndLogin("owner@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users", Long.class);
    }

    private static String cash(long amount) {
        return json("transactedOn", "2019-09-28", "description", "현금", "amount", amount, "txType", "EXPENSE",
                "category", "Groceries");
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long ledger() {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users", Long.class);
    }

    // ================================================================== 모의 오류

    @Test
    void mockedDeadlockOnceIsRetriedInNewTransactionWithoutDuplicates() {
        long before = deadlockRetry.retryCount();
        doThrow(DeadlockRetryUnitTest.deadlock()).doCallRealMethod()
                .when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());

        Res res = postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1");

        assertThat(res.status()).isEqualTo(201);
        verify(spy(), times(2)).record(anyLong(), anyString(), anyLong(), any(), any());
        assertThat(deadlockRetry.retryCount() - before).isEqualTo(1);
        assertThat(count("transactions")).isEqualTo(1);
        assertThat(count("idempotency_keys")).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertThat(ledger()).isEqualTo(1);
        // 재시도 결과 응답이 키에 저장되어, 이후 재전송도 같은 거래를 돌려준다
        assertThat(postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1")
                .json().get("transaction").get("id").asLong()).isEqualTo(res.json().get("transaction").get("id").asLong());
    }

    @Test
    void mockedDeadlockTwiceFailsWith500AndLeavesNothing() {
        long exhaustedBefore = deadlockRetry.exhaustedCount();
        doThrow(DeadlockRetryUnitTest.deadlock(), DeadlockRetryUnitTest.deadlock(), DeadlockRetryUnitTest.deadlock())
                .when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());

        Res res = postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1");

        assertThat(res.status()).isEqualTo(500);
        assertThat(res.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        verify(spy(), times(2)).record(anyLong(), anyString(), anyLong(), any(), any());   // 최대 1회 재시도
        assertThat(deadlockRetry.exhaustedCount() - exhaustedBefore).isEqualTo(1);
        assertThat(count("transactions")).isZero();
        assertThat(count("idempotency_keys")).isZero();
        assertThat(count("outbox_events")).isZero();
        assertThat(ledger()).isZero();
    }

    @Test
    void nonDeadlockDatabaseErrorIsNotRetried() {
        long before = deadlockRetry.retryCount();
        doThrow(new org.springframework.dao.DataIntegrityViolationException("dup",
                new SQLException("duplicate key", "23505")))
                .when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());

        Res res = postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1");

        assertThat(res.status()).isEqualTo(500);
        verify(spy(), times(1)).record(anyLong(), anyString(), anyLong(), any(), any());
        assertThat(deadlockRetry.retryCount() - before).isZero();
        assertThat(count("transactions")).isZero();
    }

    @Test
    void versionConflictAndValidationErrorsAreNotRetried() {
        long id = postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1")
                .json().get("transaction").get("id").asLong();
        long before = deadlockRetry.retryCount();

        assertThat(patchJson(PATH + "/" + id, json("amount", 2), "Authorization", bearer(token), "If-Match", "\"9\"")
                .status()).isEqualTo(409);
        assertThat(postJson(PATH, cash(0), "Authorization", bearer(token), "Idempotency-Key", "k-2").status())
                .isEqualTo(400);
        assertThat(deadlockRetry.retryCount() - before).isZero();
        verify(spy(), times(1)).record(anyLong(), anyString(), anyLong(), any(), any()); // 최초 등록 1회뿐
    }

    // ================================================================== 실제 PostgreSQL 교착

    /**
     * API(T1)는 users → transactions 순으로 잠근다. 테스트 연결(T2)이 먼저 거래 행을 잠근 뒤, T1이 그 행을 기다리기 시작하면
     * T2가 users 행을 요청한다(순서 위반). 먼저 기다리기 시작한 T1이 deadlock_timeout 후 교착을 감지해 40P01로 중단되고,
     * T1은 새 트랜잭션으로 한 번 재시도해 T2가 끝난 뒤 성공해야 한다.
     */
    @Test
    void realDeadlockIsDetectedByPostgresAndRetriedOnce() throws Exception {
        doCallRealMethod().when(spy()).record(anyLong(), anyString(), anyLong(), any(), any());
        long txId = postJson(PATH, cash(1_000), "Authorization", bearer(token), "Idempotency-Key", "k-1")
                .json().get("transaction").get("id").asLong();
        long retriesBefore = deadlockRetry.retryCount();

        try (Connection t2 = DriverManager.getConnection(TEST_DB.url(), TEST_DB.username(), TEST_DB.password())) {
            t2.setAutoCommit(false);
            int t2Pid;
            try (Statement s = t2.createStatement()) {
                var rs = s.executeQuery("SELECT pg_backend_pid()");
                rs.next();
                t2Pid = rs.getInt(1);
                s.executeQuery("SELECT id FROM transactions WHERE id = " + txId + " FOR UPDATE");  // T2: ③ 먼저
            }

            CompletableFuture<Res> api = CompletableFuture.supplyAsync(() -> patchJson(PATH + "/" + txId,
                    json("amount", 2_000), "Authorization", bearer(token), "If-Match", "\"0\""));
            awaitBlockedBy(t2Pid);                                                                  // T1이 T2를 기다림

            CompletableFuture<String> t2Users = CompletableFuture.supplyAsync(() -> {
                try (Statement s = t2.createStatement()) {
                    s.executeQuery("SELECT id FROM users WHERE id = " + userId + " FOR UPDATE");    // T2: ① 나중(순서 위반)
                    return "T2_GOT_USERS";
                } catch (SQLException e) {
                    return "T2_" + e.getSQLState();
                }
            });
            String t2Result = t2Users.get(15, TimeUnit.SECONDS);
            t2.rollback();                                                                          // T2 종료 → 재시도 진행

            Res res = api.get(15, TimeUnit.SECONDS);
            assertThat(t2Result).as("T1(API)이 교착 피해자가 되어 T2가 잠금을 얻어야 한다").isEqualTo("T2_GOT_USERS");
            assertThat(res.status()).isEqualTo(200);
            assertThat(res.json().get("amount").asLong()).isEqualTo(2_000);
            assertThat(res.json().get("version").asLong()).isEqualTo(1);
        }
        assertThat(deadlockRetry.retryCount() - retriesBefore).isEqualTo(1);
        assertThat(count("transactions")).isEqualTo(1);
        assertThat(ledger()).isEqualTo(2);                       // 등록 1 + 수정 1 (교착으로 버려진 시도는 반영 안 됨)
        assertThat(count("outbox_events")).isEqualTo(2);
    }

    /** API 세션이 T2(pid)의 잠금을 기다리기 시작할 때까지 대기 */
    private void awaitBlockedBy(int blockerPid) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid))", Integer.class, blockerPid);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new IllegalStateException("API transaction did not block on the test connection");
    }
}
