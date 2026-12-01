package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * CLASSIFY 중 원장이 바뀌는 경우 (테스트 전용 DB). 변경은 WireMock 응답 직전(= 트랜잭션 밖 HTTP 호출 중)에 실제 서비스로 일으킨다.
 * 확인: 오래된 결과는 하나도 저장되지 않고 재예약되며, 다시 처리한 결과만 남는다.
 */
class ClassificationConcurrencyIntegrationTest extends ClassifyTestSupport {

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    private long create(long u, String date, String desc, String category) {
        return transactionService.create(u, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse(date), desc, 30000L, "EXPENSE", category, null)).transactionId();
    }

    private long pendingClassify() {
        return count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ClassificationRequested' "
                + "AND status <> 'PUBLISHED'");
    }

    private void drain(OutboxRelay relay) {
        for (int i = 0; i < 20 && relay.runOnce().processed() > 0; i++) {
            // 남은 CLASSIFY 처리
        }
    }

    @Test
    void manualUpdateDeleteOrOverrideDuringTheCallDiscardsTheStaleResult() {
        long u = user("conc@example.com");
        long a = create(u, "2019-05-05", "power co", "Utilities");
        long b = create(u, "2019-05-06", "water co", "Utilities");
        long c = create(u, "2019-05-07", "gas co", "Utilities");
        // 첫 응답 직전: a 금액 수정, b 삭제, c 사용자 확정 (모두 ledger_version을 올린다)
        CLASSIFIER.beforeRespond = n -> {
            if (n == 1) {
                try {
                    transactionService.update(u, a, 0, PatchFields.parse(jsonMapper.readTree("{\"amount\":31000}")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                transactionService.delete(u, b, null);
                transactionService.confirmExpenseType(u, c, 0, "VARIABLE", false);
            }
        };
        OutboxRelay relay = relay();
        relay.runOnce();

        // 첫 결과(a·b·c를 FIXED로)는 버려졌다: b는 삭제 상태 그대로, c는 확정값 그대로
        assertThat(tx(c)).containsEntry("expense_type", "VARIABLE").containsEntry("is_user_overridden", true);
        assertThat(jdbcTemplate.queryForObject("SELECT expense_type FROM transactions WHERE id = ?", String.class, b))
                .isEqualTo("UNCLASSIFIED");
        drain(relay);
        assertThat(pendingClassify()).isZero();
        assertThat(tx(a)).containsEntry("expense_type", "FIXED");   // 수정 뒤 값으로 다시 분류됨
        assertThat(tx(c)).containsEntry("expense_type", "VARIABLE");
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE (payload->'_relay'->>'reschedule_count')::int = 1"))
                .isEqualTo(1);
    }

    @Test
    void csvImportDuringTheCallForcesARescheduleAndBothChangesEndUpClassified() throws Exception {
        long u = user("csvrace@example.com");
        long a = create(u, "2019-05-05", "power co", "Utilities");
        String csv = "Date,Description,Amount,Transaction Type,Category,Account Name\n"
                + "05/09/2019,Water Co,10.00,debit,Utilities,Platinum Card\n";
        String file = storage.write(csv.getBytes(StandardCharsets.UTF_8));
        imports.insertPending(u, "KAGGLE_SAMPLE", "f.csv", "b".repeat(64), new BigDecimal("1345"), file, clock.instant());
        CLASSIFIER.beforeRespond = n -> {
            if (n == 1) {
                importWorker.drain();   // 실제 CSV 적재 (users 잠금·ledger +1·ClassificationRequested)
            }
        };
        OutboxRelay relay = relay();
        relay.runOnce();
        drain(relay);
        storage.deleteQuietly(file);
        assertThat(pendingClassify()).isZero();
        assertThat(tx(a)).containsEntry("expense_type", "FIXED");
        assertThat(count("SELECT count(*)::int FROM transactions WHERE user_id = ? AND expense_type = 'UNCLASSIFIED'", u))
                .isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status = 'DEAD'")).isZero();
    }

    @Test
    void ledgerChangeBetweenSplitCallsDiscardsAllChunks() {
        long u = user("chunk@example.com");
        long a = create(u, "2019-05-05", "power co", "Utilities");
        long b = create(u, "2019-05-06", "water co", "Utilities");
        relay().runOnce();   // 두 등록 이벤트를 차례로 처리
        CLASSIFIER.reset();
        jdbcTemplate.update("UPDATE transactions SET expense_type = 'UNCLASSIFIED', classification_reason = NULL, "
                + "billing_day = NULL WHERE user_id = ?", u);
        long before = (Long) tx(a).get("version");
        event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a, b), "affected", List.of(),
                "classification_affected", List.of()));
        CLASSIFIER.beforeRespond = n -> {
            if (n == 2) {   // 두 번째 분할 요청 직전에 원장 변경
                jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
            }
        };
        OutboxRelay relay = relay(handler(1, 10));
        relay.runOnce();
        assertThat(CLASSIFIER.calls.get()).isGreaterThanOrEqualTo(2);
        // 첫 분할은 성공했지만 저장 전 버전 비교에서 전부 버려지고 재예약 결과만 남는다
        assertThat((Long) tx(a).get("version")).isEqualTo(before + 1);
        assertThat(tx(b)).containsEntry("expense_type", "FIXED");
    }

    @Test
    void saveWaitsForAUserLockAndStillAppliesWhenNothingChanged() throws Exception {
        long u = user("lockwait@example.com");
        long a = create(u, "2019-05-05", "power co", "Utilities");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = pool.submit(() -> {
            try (Connection con = dataSource.getConnection()) {
                con.setAutoCommit(false);
                try (Statement st = con.createStatement()) {
                    st.execute("SELECT id FROM users WHERE id = " + u + " FOR NO KEY UPDATE");
                    locked.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
                con.rollback();
            }
            return null;
        });
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay().runOnce());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count("SELECT count(*)::int FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()") == 0
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(tx(a)).containsEntry("expense_type", "UNCLASSIFIED");   // 잠금 대기 중에는 저장되지 않음
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertThat(tx(a)).containsEntry("expense_type", "FIXED");
    }

    @Test
    void leaseExpiringWhileWaitingForTheUserLockRollsBackTheClassification() throws Exception {
        long u = user("lockexpire@example.com");
        long a = create(u, "2019-05-05", "power co", "Utilities");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = pool.submit(() -> {
            try (Connection con = dataSource.getConnection()) {
                con.setAutoCommit(false);
                try (Statement st = con.createStatement()) {
                    st.execute("SELECT id FROM users WHERE id = " + u + " FOR NO KEY UPDATE");
                    locked.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
                con.rollback();
            }
            return null;
        });
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay().runOnce());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count("SELECT count(*)::int FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()") == 0
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        clock.set(T0.plusSeconds(600));   // 기다리는 동안 선점 만료
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.FAILED);
        assertThat(tx(a)).containsEntry("expense_type", "UNCLASSIFIED").containsEntry("version", 0L);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'")).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT last_error FROM outbox_events WHERE event_type = 'ClassificationRequested'",
                String.class)).isEqualTo("LEASE_EXPIRED:at publish");
        Map<String, Object> e = jdbcTemplate.queryForMap("SELECT status, retry_count FROM outbox_events "
                + "WHERE event_type = 'ClassificationRequested'");
        assertThat(e.get("status")).isEqualTo("PENDING");
        assertThat(((Number) e.get("retry_count")).intValue()).isEqualTo(1);
    }
}
