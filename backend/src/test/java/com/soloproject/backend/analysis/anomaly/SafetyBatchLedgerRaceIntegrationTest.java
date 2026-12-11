package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.ingestion.IngestionNormalizer;
import com.soloproject.backend.ingestion.KaggleSampleCsvAdapter;
import com.soloproject.backend.ingestion.NormalizedRow;
import com.soloproject.backend.ledger.domain.RowFingerprintGenerator;
import com.soloproject.backend.maintenance.ForecastSafetyBatch;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.TransactionService;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * P5 5-9: 04:00 안전 배치와 원장 변경(수동 거래·CSV 적재)의 실제 PostgreSQL 경쟁. 제3의 연결이 행 잠금을 잠깐 쥐어 한쪽을
 * users 잠금을 가진 채 멈춰 세우고, 다른 쪽이 그 users 잠금을 기다리는 것을 {@code pg_blocking_pids}로 확인한 뒤 놓는다.
 * <ul>
 *   <li>배치가 먼저(프로필 FOR SHARE에서 멈춤): 배치는 그때 상태로 SAFETY_BATCH 1건을 만들고, 변경은 그 뒤 반영된다.</li>
 *   <li>변경이 먼저(같은 fingerprint의 미커밋 행 때문에 거래 INSERT에서 멈춤): 배치는 후보로 고른 뒤 users 잠금을 얻고 나서 상태를
 *       다시 보고, 새 분석 이벤트가 있으므로 SAFETY_BATCH를 만들지 않는다(잠금 뒤 재확인).</li>
 * </ul>
 * 끝에 파이프라인을 마저 처리하면 최신 원장 기준 스냅샷·알림이 독립 기대값과 같고, 교착·이벤트 잔여가 없다. Analytics는 WireMock 가짜다.
 */
class SafetyBatchLedgerRaceIntegrationTest extends PipelineWireMockSupport {

    private static final ForecastSafetyBatch.Limits LIMITS = new ForecastSafetyBatch.Limits(2000, 500, 200);

    @Autowired private ForecastSafetyBatch safety;
    @Autowired private TransactionService transactionService;

    private ExecutorService pool;
    private OutboxRelay relay;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
        relay = relay(analytics());
        anomalyAlertUnion.clear();
        budgetAlertUnion.clear();
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    private record Setup(long user, String email) {
    }

    /** 가입·프로필·CSV 적재·분석까지 끝낸 뒤 시계를 30일 밀어 스냅샷을 28일 이상 지난 상태로 만든다 (안전 배치 후보) */
    private Setup analysedUserWithAgedSnapshot() {
        String email = "race-" + UUID.randomUUID() + "@example.com";
        String token = signupVerifiedAndLogin(email, PASSWORD);
        putProfile(token, null, 201);
        assertThat(upload(token, UUID.randomUUID().toString(), csvA()).status()).isEqualTo(202);
        assertThat(worker.drain()).isEqualTo(1);
        drain(relay);
        long u = userId(email);
        verifyUser("before-race", u, analytics());
        clock.advance(Duration.ofDays(30));
        return new Setup(u, email);
    }

    private int pid(Connection c) throws Exception {
        try (ResultSet rs = c.createStatement().executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private int awaitBlockedBy(int blocker) throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            List<Integer> pids = jdbcTemplate.queryForList("""
                    SELECT pid FROM pg_stat_activity WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))""",
                    Integer.class, blocker);
            if (!pids.isEmpty()) {
                return pids.getFirst();
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no session blocked by pid " + blocker);
    }

    private int safetyEvents(long u) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND event_type = 'ForecastRequested'
                   AND payload ->> 'trigger' = 'SAFETY_BATCH'""", Integer.class, u);
    }

    private long deadlocks() {
        return jdbcTemplate.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                Long.class);
    }

    private static final String EXTRA_CSV_HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name\n";

    /** 기준 기간 안의 새 식당 거래 3건 (예측이 바뀐다) */
    private static byte[] extraCsv() {
        DateTimeFormatter us = DateTimeFormatter.ofPattern("M/d/yyyy");
        StringBuilder b = new StringBuilder(EXTRA_CSV_HEADER);
        for (int i = 0; i < 3; i++) {
            b.append(LocalDate.parse("2019-09-05").plusDays(i * 7L).format(us)).append(",Corner Deli,16,debit,Restaurants,Platinum Card\n");
        }
        return b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private void lockProfile(Connection blocker, long u) throws Exception {
        try (PreparedStatement ps = blocker.prepareStatement("SELECT user_id FROM financial_profiles WHERE user_id = ? FOR UPDATE")) {
            ps.setLong(1, u);
            ps.executeQuery().close();
        }
    }

    /** 같은 fingerprint의 미커밋 행: 상대의 거래 INSERT가 이 트랜잭션이 끝날 때까지 기다린다 (상대는 이미 users를 쥐었다) */
    private void holdFingerprint(Connection blocker, long u, String source, String fingerprint) throws Exception {
        try (PreparedStatement ps = blocker.prepareStatement("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, row_fingerprint)
                VALUES (?, ?, DATE '2019-09-01', 'blocker', 'blocker', 1, 'EXPENSE', 'Restaurants', ?)""")) {
            ps.setLong(1, u);
            ps.setString(2, source);
            ps.setString(3, fingerprint);
            ps.executeUpdate();
        }
    }

    private Future<?> manual(long u, String key) {
        return pool.submit(() -> transactionService.create(u, key, new CreateTransactionRequest(LocalDate.parse("2019-09-12"),
                "Corner Deli", 21_500L, "EXPENSE", "Restaurants", null)));
    }

    private void finishAndVerify(String phase, long u) {
        drain(relay);
        assertSettled(u);
        verifyUser(phase, u, analytics());
    }

    @Test
    void aManualTransactionArrivingWhileTheBatchHoldsTheUserIsAppliedAfterTheBatchRequest() throws Exception {
        Setup s = analysedUserWithAgedSnapshot();
        long before = deadlocks();
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            lockProfile(blocker, s.user());
            Future<ForecastSafetyBatch.RunResult> batch = pool.submit(() -> safety.runOnce(LIMITS, 0, () -> true));
            int batchPid = awaitBlockedBy(pid(blocker));                       // 배치가 users를 쥐고 프로필에서 멈춤
            Future<?> edit = manual(s.user(), UUID.randomUUID().toString());
            awaitBlockedBy(batchPid);                                          // 수동 등록이 users를 기다린다
            blocker.rollback();
            assertThat(batch.get(30, TimeUnit.SECONDS).created()).isEqualTo(1);
            edit.get(30, TimeUnit.SECONDS);
        }
        assertThat(safetyEvents(s.user())).isEqualTo(1);
        finishAndVerify("batch-first-manual", s.user());
        assertThat(deadlocks() - before).isZero();
    }

    @Test
    void aManualTransactionHoldingTheUserMakesTheBatchSkipAfterItsLockedRecheck() throws Exception {
        Setup s = analysedUserWithAgedSnapshot();
        long before = deadlocks();
        String key = UUID.randomUUID().toString();
        String fp = RowFingerprintGenerator.manual(s.user(), key, clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            holdFingerprint(blocker, s.user(), "MANUAL", fp);
            Future<?> edit = manual(s.user(), key);
            int editPid = awaitBlockedBy(pid(blocker));                        // 수동 등록이 users를 쥐고 INSERT에서 멈춤
            Future<ForecastSafetyBatch.RunResult> batch = pool.submit(() -> safety.runOnce(LIMITS, 0, () -> true));
            awaitBlockedBy(editPid);                                           // 배치가 후보로 고른 뒤 users를 기다린다
            blocker.rollback();
            edit.get(30, TimeUnit.SECONDS);
            ForecastSafetyBatch.RunResult r = batch.get(30, TimeUnit.SECONDS);
            assertThat(r.inspected()).as("the user was a candidate when the batch scanned").isPositive();
            assertThat(r.created()).isZero();                                  // 잠금 뒤 대기 이벤트를 보고 건너뜀
        }
        assertThat(safetyEvents(s.user())).isZero();
        finishAndVerify("manual-first", s.user());
        assertThat(deadlocks() - before).isZero();
    }

    @Test
    void aCsvLoadArrivingWhileTheBatchHoldsTheUserIsAppliedAfterTheBatchRequest() throws Exception {
        Setup s = analysedUserWithAgedSnapshot();
        String token = signupAndLoginAgain(s.email());
        assertThat(upload(token, UUID.randomUUID().toString(), extraCsv()).status()).isEqualTo(202);
        long before = deadlocks();
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            lockProfile(blocker, s.user());
            Future<ForecastSafetyBatch.RunResult> batch = pool.submit(() -> safety.runOnce(LIMITS, 0, () -> true));
            int batchPid = awaitBlockedBy(pid(blocker));
            Future<Integer> load = pool.submit(worker::drain);
            awaitBlockedBy(batchPid);                                          // 적재가 users를 기다린다
            blocker.rollback();
            assertThat(batch.get(30, TimeUnit.SECONDS).created()).isEqualTo(1);
            assertThat(load.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(safetyEvents(s.user())).isEqualTo(1);
        finishAndVerify("batch-first-csv", s.user());
        assertThat(deadlocks() - before).isZero();
    }

    @Test
    void aCsvLoadHoldingTheUserMakesTheBatchSkipAfterItsLockedRecheck() throws Exception {
        Setup s = analysedUserWithAgedSnapshot();
        String token = signupAndLoginAgain(s.email());
        assertThat(upload(token, UUID.randomUUID().toString(), extraCsv()).status()).isEqualTo(202);
        LocalDate today = LocalDate.ofInstant(clock.instant(), TimeConfig.BUSINESS_ZONE);
        NormalizedRow first = IngestionNormalizer.normalize(s.user(), new KaggleSampleCsvAdapter().parse(extraCsv()),
                new BigDecimal("1345"), today).rows().getFirst();
        long before = deadlocks();
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            holdFingerprint(blocker, s.user(), "CSV", first.rowFingerprint());
            Future<Integer> load = pool.submit(worker::drain);
            int loadPid = awaitBlockedBy(pid(blocker));                        // 적재가 users를 쥐고 INSERT에서 멈춤
            Future<ForecastSafetyBatch.RunResult> batch = pool.submit(() -> safety.runOnce(LIMITS, 0, () -> true));
            awaitBlockedBy(loadPid);
            blocker.rollback();
            assertThat(load.get(30, TimeUnit.SECONDS)).isEqualTo(1);
            ForecastSafetyBatch.RunResult r = batch.get(30, TimeUnit.SECONDS);
            assertThat(r.inspected()).isPositive();
            assertThat(r.created()).isZero();
        }
        assertThat(safetyEvents(s.user())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ? "
                + "AND normalized_description = ?", Integer.class, s.user(), first.normalizedDescription())).isEqualTo(3);
        finishAndVerify("csv-first", s.user());
        assertThat(deadlocks() - before).isZero();
    }

    /** 시계를 민 뒤에는 이전 토큰이 만료되므로 다시 로그인한다 */
    private String signupAndLoginAgain(String email) {
        Res r = postJson("/api/v1/auth/login", json("email", email, "password", PASSWORD));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }
}
