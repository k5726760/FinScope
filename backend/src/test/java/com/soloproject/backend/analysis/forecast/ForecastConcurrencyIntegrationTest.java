package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * FORECAST 중 원장·분석·프로필이 바뀌는 경우 (테스트 전용 DB, 실제 PostgreSQL 잠금). 변경은 WireMock 응답 직전(= HTTP 호출 중)에
 * 실제 서비스로 일으킨다. 오래된 결과·예산 알림은 저장되지 않고 기존 스냅샷이 보존되는지, 늦은 작업자의 저장이 0건인지 본다.
 */
class ForecastConcurrencyIntegrationTest extends ForecastTestSupport {

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(3);
        clock.set(Instant.parse("2019-10-20T03:00:00Z"));
    }

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    /** 예측 가능한 사용자: 관측 92일, 예산 100,000, 10-01에 예산 초과 지출 (예산 알림이 저장되는지로 결과 저장을 판별) */
    private long seeded(String email) {
        long u = user(email);
        profile(u, "2019-10-03", 3_100_000, 0);
        coverage(u, "2019-07-01", "2019-10-03");
        row(u, "2019-08-10", "Food", 30_000, "VARIABLE", false);
        row(u, "2019-10-01", "Food", 500_000, "VARIABLE", false);
        return u;
    }

    private void assertNothingSaved(long u) {
        assertThat(snapshot(u, "2019-10-01")).isNull();
        assertThat(count("SELECT count(*)::int FROM alerts WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED'", u))
                .isZero();
    }

    @Test
    void ledgerChangesDuringTheCallDiscardTheResult() {
        long u = seeded("c1@example.com");
        long e = profileEvent(u);
        FORECASTER.beforeRespond = n -> transactionService.create(u, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse("2019-08-11"), "new", 1000L, "EXPENSE", "Shopping", null));
        relay().runOnce();
        assertThat(status(e)).isEqualTo("PUBLISHED");        // Discarded
        assertNothingSaved(u);
        // 새 원장 변경은 자기 파이프라인(CLASSIFY)을 남겼다
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ClassificationRequested' "
                + "AND status = 'PENDING'")).isEqualTo(1);
    }

    @Test
    void profileAndAnalysisVersionChangesAndANewPendingAnalysisDuringTheCallDiscard() {
        long u = seeded("c2@example.com");
        profileEvent(u);
        FORECASTER.beforeRespond = n -> profileService.put(u, new ProfileRequest(1_000_000L, LocalDate.parse("2019-10-05"),
                "MONTHLY", 3_100_000L, 25, null, 0L), 0L);   // 기준일 변경 (프로필 버전 +1)
        assertThat(relay(handler()).process(claim(u))).isEqualTo(OutboxRelay.Result.PUBLISHED);
        assertNothingSaved(u);

        long v = seeded("c3@example.com");
        profileEvent(v);
        FORECASTER.beforeRespond = n -> jdbcTemplate.update(
                "UPDATE users SET analysis_version = analysis_version + 1 WHERE id = ?", v);
        assertThat(relay(handler()).process(claim(v))).isEqualTo(OutboxRelay.Result.PUBLISHED);
        assertNothingSaved(v);

        long w = seeded("c4@example.com");
        profileEvent(w);
        FORECASTER.beforeRespond = n -> tx.execute(s -> recorder.record(w, "TRANSACTION", w,
                OutboxEventType.AnomalyCheckRequested, Map.of()));   // 버전 변화 없이 분석 대기만 생김
        assertThat(relay(handler()).process(claim(w))).isEqualTo(OutboxRelay.Result.PUBLISHED);
        assertNothingSaved(w);
    }

    /** 앞 사례가 남긴 다른 사용자의 이벤트를 치우고 이 사용자의 FORECAST를 선점한다 */
    private com.soloproject.backend.outbox.ClaimedEvent claim(long userId) {
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED' WHERE status = 'PENDING' AND user_id <> ?",
                userId);
        com.soloproject.backend.outbox.OutboxRepository.ClaimResult r = tx.execute(s -> repository.claim(
                java.util.Set.of(OutboxEventType.ForecastRequested), props.lease(), props.maxFailures()));
        com.soloproject.backend.outbox.ClaimedEvent e = ((com.soloproject.backend.outbox.OutboxRepository.Claimed) r).event();
        assertThat(e.userId()).isEqualTo(userId);
        return e;
    }

    @Test
    void realCsvImportDuringTheCallDiscardsAndLeavesItsOwnPipeline() {
        long u = seeded("c5@example.com");
        profileEvent(u);
        String file = storage.write(("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n2019-09-05,카드A,가게,10000,일반음식점,N\n")
                .getBytes(StandardCharsets.UTF_8));
        imports.insertPending(u, "DOMESTIC_CARD", "f.csv", "d".repeat(64), null, file, clock.instant());
        FORECASTER.beforeRespond = n -> importWorker.drain();
        relay().runOnce();
        storage.deleteQuietly(file);
        assertNothingSaved(u);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ClassificationRequested'")).isEqualTo(1);
    }

    private Future<?> holdUserLock(long u, CountDownLatch locked, CountDownLatch release, boolean bumpLedger) {
        return pool.submit(() -> {
            try (Connection con = dataSource.getConnection()) {
                con.setAutoCommit(false);
                try (Statement st = con.createStatement()) {
                    st.execute("SELECT id FROM users WHERE id = " + u + " FOR NO KEY UPDATE");
                    if (bumpLedger) {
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

    private void waitForLockWait() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count("SELECT count(*)::int FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                + "AND datname = current_database()") == 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    @Test
    void saveWaitsForTheUserLockThenSeesTheCommittedChangeAndOtherUsersAreNotBlocked() throws Exception {
        long u = seeded("c6@example.com");
        long other = user("c6b@example.com");
        profileEvent(u);
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        FORECASTER.beforeRespond = n -> {
            inCall.countDown();
            try {
                go.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        OutboxRelay relay = relay();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay.runOnce());
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();                    // HTTP 호출 중에는 잠금이 없다: 같은·다른 사용자 모두 막히지 않는다
        transactionService.create(other, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse("2019-10-01"), "x", 1000L, "EXPENSE", "Shopping", null));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = holdUserLock(u, locked, release, true);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        waitForLockWait();
        assertThat(snapshot(u, "2019-10-01")).isNull();      // 잠금 대기 중
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertNothingSaved(u);                               // 기다린 뒤 새 원장 버전을 읽고 버렸다
    }

    @Test
    void leaseExpiringWhileWaitingForTheUserLockRollsBackEverything() throws Exception {
        long u = seeded("c7@example.com");
        long e = profileEvent(u);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = holdUserLock(u, locked, release, false);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        Instant start = clock.instant();
        Future<OutboxRelay.TickResult> run = pool.submit(() -> relay().runOnce());
        waitForLockWait();
        clock.set(start.plusSeconds(600));
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(run.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.FAILED);
        assertThat(lastError(e)).isEqualTo("LEASE_EXPIRED:at publish");
        assertThat(retryCount(e)).isEqualTo(1);
        assertNothingSaved(u);
    }

    @Test
    void anotherWorkerReclaimsAndTheLateWorkerSavesNothing() throws Exception {
        long u = seeded("c8@example.com");
        long e = profileEvent(u);
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        FORECASTER.beforeRespond = n -> {
            if (n == 1) {
                inCall.countDown();
                try {
                    resume.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        OutboxRelay late = relay(handler(newClient(Duration.ofSeconds(15)), new ForecastConfig.Limits(20000, 8_000_000)));
        Future<OutboxRelay.TickResult> lateRun = pool.submit(() -> late.runOnce());
        assertThat(inCall.await(10, TimeUnit.SECONDS)).isTrue();
        clock.set(clock.instant().plusSeconds(600));
        assertThat(relay().runOnce().results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        Object generated = snapshot(u, "2019-10-01").get("generated_at");
        resume.countDown();
        assertThat(lateRun.get(20, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(snapshot(u, "2019-10-01").get("generated_at")).isEqualTo(generated);   // 늦은 저장 0건
        assertThat(count("SELECT count(*)::int FROM alerts WHERE alert_type = 'DAILY_BUDGET_EXCEEDED'")).isEqualTo(1);
    }
}
