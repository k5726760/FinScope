package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * ANOMALY 중 원장이 바뀌는 경우 (테스트 전용 DB, 실제 PostgreSQL 잠금). 변경은 WireMock 응답 직전(= 트랜잭션 밖 HTTP 호출 중)에
 * 실제 서비스로 일으킨다. 확인: 오래된 결과·알림·후속 이벤트는 하나도 저장되지 않고, 끝까지 처리하면 현재 원장의 전체 재계산과 같다.
 * K8(대상 거래 FOR UPDATE 생략)의 정합성도 여기서 본다: 모든 거래 변경 경로가 users를 먼저 잠그기 때문에 저장 중에는 거래가 바뀌지 않는다.
 */
class AnomalyConcurrencyIntegrationTest extends AnomalyTestSupport {

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(3);
    }

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    private long create(long u, String date, String desc, long amount) {
        return transactionService.create(u, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse(date), desc, amount, "EXPENSE", "Restaurants", null))
                .transactionId();
    }

    private long version(long id) {
        return (Long) tx(id).get("version");
    }

    private void assertEqualsFullRecompute(long u) {
        fullRecompute(u).forEach((id, j) -> assertThat(stored(id)).as("tx %d", id).isEqualTo(j.stored()));
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status = 'DEAD'")).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type <> 'ForecastRequested' "
                + "AND status <> 'PUBLISHED'")).isZero();
    }

    /** 사용자 u 거래 12건 + 큰 거래 하나를 등록하고 CLASSIFY만 처리한다 (ANOMALY 이벤트 1건이 남는다) */
    private long seed(long u, List<Long> base) {
        for (int i = 0; i < 12; i++) {
            base.add(create(u, LocalDate.parse("2026-07-01").plusDays(i * 5L).toString(), "s" + i, 10000 + 500L * (i % 4)));
        }
        long big = create(u, "2026-11-20", "big", 90000);
        drain(relay(classifier()));
        return big;
    }

    @Test
    void updateDeleteAndOverrideDuringTheCallDiscardTheStaleResult() {
        long u = user("c1@example.com");
        profile(u, "2026-11-25");
        List<Long> base = new java.util.ArrayList<>();
        long big = seed(u, base);
        AtomicReference<Object> seenAfterFirst = new AtomicReference<>("unset");
        DETECTOR.beforeRespond = n -> {
            if (n == 1) {
                try {
                    transactionService.update(u, base.get(0), version(base.get(0)),
                            PatchFields.parse(jsonMapper.readTree("{\"amount\":95000}")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                transactionService.delete(u, base.get(1), null);
                transactionService.confirmExpenseType(u, base.get(2), version(base.get(2)), "FIXED", false);
            } else if (n == 2) {
                seenAfterFirst.set(tx(big).get("anomaly_reason"));
            }
        };
        drain(relay(classifier(), handler()));
        assertThat(seenAfterFirst.get()).isNull();   // 첫 호출 결과(변경 전 원장)는 저장되지 않았다
        assertEqualsFullRecompute(u);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested' "
                + "AND (payload->'_relay'->>'reschedule_count')::int = 1")).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM alerts WHERE transaction_id = ?", big)).isLessThanOrEqualTo(1);
    }

    @Test
    void realCsvImportDuringTheCallForcesARescheduleAndEverythingEndsUpJudged() {
        long u = user("c2@example.com");
        List<Long> base = new java.util.ArrayList<>();
        seed(u, base);
        StringBuilder csv = new StringBuilder("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n");
        for (int i = 0; i < 5; i++) {
            csv.append("2026-10-").append(String.format("%02d", 10 + i)).append(",카드A,가게").append(i).append(",")
                    .append(12000 + i * 100).append(",일반음식점,N\n");
        }
        String file = storage.write(csv.toString().getBytes(StandardCharsets.UTF_8));
        imports.insertPending(u, "DOMESTIC_CARD", "f.csv", "d".repeat(64), null, file, clock.instant());
        DETECTOR.beforeRespond = n -> {
            if (n == 1) {
                importWorker.drain();   // 실제 적재: users 잠금 · ledger +1 · ClassificationRequested
            }
        };
        drain(relay(classifier(), handler()));
        storage.deleteQuietly(file);
        assertEqualsFullRecompute(u);
        assertThat(count("SELECT count(*)::int FROM transactions WHERE user_id = ? AND source = 'CSV' "
                + "AND anomaly_checked_at IS NULL", u)).isZero();
    }

    @Test
    void ledgerChangeBetweenSplitCallsDiscardsEveryChunk() {
        long u = user("c3@example.com");
        series(u, "2019-01-01", 12, "Restaurants");
        List<Long> ts = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ts.add(row(u, LocalDate.parse("2019-03-01").plusDays(i).toString(), "Restaurants", 90000, "VARIABLE"));
        }
        event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", ts, "affected", List.of()));
        AtomicReference<Long> versionDuringSecond = new AtomicReference<>();
        DETECTOR.beforeRespond = n -> {
            if (n == 2) {   // 두 번째 분할 요청 직전
                versionDuringSecond.set(version(ts.getFirst()));
                jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
            }
        };
        drain(relay(handler(2, 5000, 200_000)));
        assertThat(versionDuringSecond.get()).isZero();
        ts.forEach(id -> assertThat(version(id)).isEqualTo(1L));   // 재예약 뒤 한 번만 저장
        assertThat(DETECTOR.calls.get()).isEqualTo(4);
        assertThat(analysis(u)).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isEqualTo(1);
    }

    private Future<?> holdUserLock(long u, CountDownLatch locked, CountDownLatch release, Runnable inside) {
        return pool.submit(() -> {
            try (Connection con = dataSource.getConnection()) {
                con.setAutoCommit(false);
                try (Statement st = con.createStatement()) {
                    st.execute("SELECT id FROM users WHERE id = " + u + " FOR NO KEY UPDATE");
                    inside.run();
                    if (inside != NOTHING) {
                        st.execute("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = " + u);
                    }
                    locked.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
                con.commit();
            }
            return null;
        });
    }

    private static final Runnable NOTHING = () -> { };

    private void waitForLockWait() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count("SELECT count(*)::int FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                + "AND datname = current_database()") == 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    @Test
    void saveWaitsForTheUserLockOtherUsersAreNotBlockedAndALedgerChangeCommittedMeanwhileIsDetected()
            throws Exception {
        long u = user("c4@example.com");
        long other = user("c4b@example.com");
        series(u, "2019-01-01", 12, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t), "affected", List.of()));

        // ① 잠금만 쥔 경우: 저장은 기다렸다가 그대로 저장된다. 그동안 다른 사용자의 등록은 막히지 않는다
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = holdUserLock(u, locked, release, NOTHING);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay().runOnce());
        waitForLockWait();
        assertThat(tx(t).get("anomaly_reason")).isNull();
        long started = System.nanoTime();
        transactionService.create(other, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse("2026-11-01"), "x", 1000L, "EXPENSE", "Restaurants", null));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertThat(tx(t).get("is_anomaly")).isEqualTo(true);

        // ② 잠금을 쥔 쪽이 원장을 바꾸고 커밋: 기다린 저장은 새 버전을 읽고 결과를 버린 뒤 재예약한다
        event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t), "affected", List.of()));
        jdbcTemplate.update("UPDATE transactions SET amount_krw = 1200, version = version + 1 WHERE id = ?", t);
        long before = version(t);
        CountDownLatch locked2 = new CountDownLatch(1);
        CountDownLatch release2 = new CountDownLatch(1);
        DETECTOR.beforeRespond = n -> { };
        Future<OutboxRelay.Result> run2;
        Future<?> holder2;
        // HTTP 응답 직전에 잠금 + 원장 변경을 시작해 저장이 그 뒤에 오게 한다
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch holderReady = new CountDownLatch(1);
        DETECTOR.beforeRespond = n -> {
            inCall.countDown();
            try {
                holderReady.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        OutboxRelay single = relay();
        run2 = pool.submit(() -> single.process(claim(single)));
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();
        holder2 = holdUserLock(u, locked2, release2, () -> { });
        assertThat(locked2.await(10, TimeUnit.SECONDS)).isTrue();
        holderReady.countDown();
        waitForLockWait();
        release2.countDown();
        holder2.get(10, TimeUnit.SECONDS);
        assertThat(run2.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Result.PUBLISHED);
        assertThat(version(t)).isEqualTo(before);   // 버전 불일치로 버려짐
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested' "
                + "AND status = 'PENDING' AND (payload->'_relay'->>'reschedule_count')::int = 1")).isEqualTo(1);
        drain(relay());
        assertThat(stored(t)).isEqualTo(fullRecompute(u).get(t).stored());
    }

    /** 다음 이벤트 하나를 선점만 한다 */
    private com.soloproject.backend.outbox.ClaimedEvent claim(OutboxRelay relay) {
        com.soloproject.backend.outbox.OutboxRepository.ClaimResult r = tx.execute(s -> repository.claim(
                relay.supportedTypes(), props.lease(), props.maxFailures()));
        return ((com.soloproject.backend.outbox.OutboxRepository.Claimed) r).event();
    }

    @Test
    void leaseExpiringWhileWaitingForTheUserLockRollsBackEverything() throws Exception {
        long u = user("c5@example.com");
        profile(u, "2019-03-05");
        series(u, "2019-01-01", 12, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        long e = event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t), "affected", List.of()));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = holdUserLock(u, locked, release, NOTHING);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay().runOnce());
        waitForLockWait();
        clock.set(T0.plusSeconds(600));   // 기다리는 동안 선점 만료
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.FAILED);
        assertThat(tx(t)).containsEntry("version", 0L).containsEntry("is_anomaly", false);
        assertThat(analysis(u)).isZero();
        assertThat(count("SELECT count(*)::int FROM alerts")).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isZero();
        assertThat(lastError(e)).isEqualTo("LEASE_EXPIRED:at publish");
        assertThat(status(e)).isEqualTo("PENDING");
        assertThat(retryCount(e)).isEqualTo(1);
    }

    @Test
    void anotherWorkerReclaimsAfterExpiryAndTheLateWorkerSavesNothing() throws Exception {
        long u = user("c6@example.com");
        profile(u, "2019-03-05");
        series(u, "2019-01-01", 12, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        long e = event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t), "affected", List.of()));
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        DETECTOR.beforeRespond = n -> {
            if (n == 1) {
                inCall.countDown();
                try {
                    resume.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        HttpAnalyticsClient slowClient = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + server.port(),
                "fake-token-" + UUID.randomUUID(), Duration.ofSeconds(1), Duration.ofSeconds(15),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
        OutboxRelay late = relay(new AnomalyStageHandler(reader, writer, slowClient,
                new AnomalyConfig.Limits(200, 5000, 200_000), clock));
        Future<OutboxRelay.TickResult> lateRun = pool.submit(() -> late.runOnce());
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();
        clock.set(T0.plusSeconds(600));                          // A의 선점 만료
        OutboxRelay.TickResult b = relay().runOnce();             // B가 다시 선점해 끝낸다
        assertThat(b.results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        resume.countDown();
        assertThat(lateRun.get(20, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(retryCount(e)).isEqualTo(1);                   // 만료 재선점 1회 (K9)
        assertThat(version(t)).isEqualTo(1L);                     // 결과는 한 번만 반영
        assertThat(analysis(u)).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM alerts")).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isEqualTo(1);
    }
}
