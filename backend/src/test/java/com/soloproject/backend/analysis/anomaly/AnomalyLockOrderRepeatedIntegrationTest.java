package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.PatchFields;

/**
 * P5 완료 기준 "잠금 순서 동시 실행 100회" (PLAN P5, AGENTS §9.3): 수동 거래 수정과 같은 사용자의 이상 판정 저장을 실제
 * PostgreSQL 트랜잭션으로 동시에 100번 겹친다. 매 회 실제 잠금 경쟁이 생기도록 제3의 연결이 행 잠금을 잠깐 쥐어 한쪽을
 * users 잠금을 가진 채 멈춰 세우고, 다른 쪽이 그 users 잠금을 기다리는 것을 {@code pg_blocking_pids}로 확인한 뒤 놓는다.
 * <ul>
 *   <li>짝수 회: 수정(TransactionService.update)이 users를 쥔 채 거래 행에서 멈추고 → 판정 저장이 users를 기다린다 → 판정은 원장 변경을
 *       보고 재예약된다(저장 0건).</li>
 *   <li>홀수 회: 판정 저장이 users를 쥔 채 대상 거래 UPDATE에서 멈추고 → 수정이 users를 기다린다 → 판정 저장 후 수정이 반영된다.</li>
 * </ul>
 * 수정은 서비스를 직접 불러 {@code DeadlockRetry}를 거치지 않는다(교착이 재시도로 가려지지 않는다). 교착은 예외·relay 실패 기록·
 * {@code pg_stat_database.deadlocks} 증가로 각각 센다. 100회 통과는 이 두 경로 조합의 교착 부재 근거일 뿐 모든 교착 부재의 증명이 아니다.
 */
class AnomalyLockOrderRepeatedIntegrationTest extends AnomalyTestSupport {

    private static final int ROUNDS = 100;
    private ExecutorService pool;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    private long version(long id) {
        return (Long) tx(id).get("version");
    }

    private int pid(Connection c) throws Exception {
        try (ResultSet rs = c.createStatement().executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** blocker에게 막힌 세션의 pid (없으면 기다림) */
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

    private long deadlocks() {
        return jdbcTemplate.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                Long.class);
    }

    /** 이 relay는 CLASSIFY·ANOMALY만 처리한다(FORECAST 처리기 없음): ForecastRequested는 PENDING으로 남는 것이 정상이다 */
    private int pending(long u) {
        return count("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status IN ('PENDING', 'PROCESSING') "
                + "AND event_type <> 'ForecastRequested'", u);
    }

    @Test
    void manualEditsAndAnomalySavesOverlapAHundredTimesWithoutDeadlockAndEndOnTheLatestLedger() throws Exception {
        long u = user("lock100@example.com");
        profile(u, "2026-11-25");
        List<Long> base = series(u, "2026-01-01", 40, "Restaurants");
        event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", base,
                "affected", List.of(affected("Restaurants", "2026-01-01"))));      // 기준 거래도 처음에 판정해 둔다
        long m = transactionService.create(u, UUID.randomUUID().toString(), new CreateTransactionRequest(
                LocalDate.parse("2026-02-20"), "edited", 20_000L, "EXPENSE", "Restaurants", null)).transactionId();
        OutboxRelay relay = relay(classifier(), handler());
        drain(relay);
        // 경쟁 구간에서는 한 tick에 1건만 처리한다: 같은 tick이 수정이 만든 후속 이벤트까지 이어서 처리하면 회차 결과를 가를 수 없다
        com.soloproject.backend.outbox.OutboxProperties one = new com.soloproject.backend.outbox.OutboxProperties(false,
                java.time.Duration.ofSeconds(5), 1, java.time.Duration.ofSeconds(120), java.time.Duration.ofMinutes(15), 1,
                5, 5, java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(600), java.time.Duration.ofSeconds(30),
                java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(30));
        OutboxRelay single = new OutboxRelay(repository, recorder,
                new com.soloproject.backend.outbox.OutboxFailurePolicy(one, () -> 1234), one, List.of(classifier(), handler()),
                transactionManager);
        long deadlocksBefore = deadlocks();
        int editFirst = 0;
        int saveFirst = 0;
        int rescheduled = 0;
        int savedThenEdited = 0;
        for (int i = 0; i < ROUNDS; i++) {
            assertThat(pending(u)).isZero();
            LocalDate d = LocalDate.parse("2026-03-01").plusDays(i);
            long t = row(u, d.toString(), "Restaurants", i % 2 == 0 ? 1_100 : 90_000, "VARIABLE");
            long e = event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t),
                    "affected", List.of(affected("Restaurants", d.toString()))));
            long ledgerBefore = ledger(u);
            long analysisBefore = analysis(u);
            long amount = 30_000 + i;                                          // 매 회 실제로 다른 값 (같은 값이면 변경 없음)
            long v = version(m);
            try (Connection blocker = dataSource.getConnection()) {
                blocker.setAutoCommit(false);
                int blockerPid = pid(blocker);
                Future<?> edit;
                Future<OutboxRelay.TickResult> save;
                if (i % 2 == 0) {
                    // 수정이 users를 쥐고 거래 행(m)에서 멈춘다 → 판정 저장이 users를 기다린다
                    try (PreparedStatement ps = blocker.prepareStatement("SELECT id FROM transactions WHERE id = ? FOR UPDATE")) {
                        ps.setLong(1, m);
                        ps.executeQuery().close();
                    }
                    edit = pool.submit(() -> transactionService.update(u, m, v,
                            PatchFields.parse(jsonMapper.readTree("{\"amount\":" + amount + "}"))));
                    int editPid = awaitBlockedBy(blockerPid);
                    save = pool.submit(single::runOnce);
                    awaitBlockedBy(editPid);                                   // 판정 저장이 수정의 users 잠금을 기다린다
                    editFirst++;
                } else {
                    // 판정 저장이 users를 쥐고 대상 거래(t) UPDATE에서 멈춘다 → 수정이 users를 기다린다
                    try (PreparedStatement ps = blocker.prepareStatement("SELECT id FROM transactions WHERE id = ? FOR UPDATE")) {
                        ps.setLong(1, t);
                        ps.executeQuery().close();
                    }
                    save = pool.submit(single::runOnce);
                    int savePid = awaitBlockedBy(blockerPid);
                    edit = pool.submit(() -> transactionService.update(u, m, v,
                            PatchFields.parse(jsonMapper.readTree("{\"amount\":" + amount + "}"))));
                    awaitBlockedBy(savePid);                                   // 수정이 판정 저장의 users 잠금을 기다린다
                    saveFirst++;
                }
                blocker.rollback();
                edit.get(30, TimeUnit.SECONDS);                                  // 교착이면 여기서 예외 (재시도 없음)
                OutboxRelay.TickResult r = save.get(30, TimeUnit.SECONDS);
                assertThat(r.results()).as("round %d", i).containsExactly(OutboxRelay.Result.PUBLISHED);
            }
            assertThat(status(e)).isEqualTo("PUBLISHED");
            assertThat(lastError(e)).isNull();
            assertThat(ledger(u)).as("round %d edit applied once", i).isEqualTo(ledgerBefore + 1);
            assertThat((Long) tx(m).get("version")).isEqualTo(v + 1);
            if (i % 2 == 0) {
                // 판정은 원장 변경을 보고 재예약됐다: 같은 이벤트로는 저장 0건
                assertThat(tx(t).get("anomaly_checked_at")).isNull();
                assertThat(analysis(u)).isEqualTo(analysisBefore);
                assertThat(count("SELECT count(*)::int FROM outbox_events WHERE payload -> '_relay' ->> 'rescheduled_from' = "
                        + "(SELECT event_id::text FROM outbox_events WHERE id = ?)", e)).isEqualTo(1);
                rescheduled++;
            } else {
                assertThat(tx(t).get("anomaly_checked_at")).isNotNull();       // 판정이 먼저 저장됐다
                assertThat(analysis(u)).isEqualTo(analysisBefore + 1);
                savedThenEdited++;
            }
            drain(relay);                                                      // 재예약·수정 파이프라인 마무리
        }
        assertThat(pending(u)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status = 'DEAD'", u)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND last_error LIKE '%40P01%'", u)).isZero();
        fullRecompute(u).forEach((id, j) -> assertThat(stored(id)).as("tx %d", id).isEqualTo(j.stored()));
        Thread.sleep(1_200);                                                   // 통계 반영 대기 (pg_stat 누적 통계)
        long deadlocksDelta = deadlocks() - deadlocksBefore;
        assertThat(deadlocksDelta).isZero();
        assertThat(editFirst + saveFirst).isEqualTo(ROUNDS);
        System.out.printf("lock-order rounds=%d editFirst=%d saveFirst=%d rescheduled=%d savedThenEdited=%d deadlocks=%d%n",
                ROUNDS, editFirst, saveFirst, rescheduled, savedThenEdited, deadlocksDelta);
    }
}
