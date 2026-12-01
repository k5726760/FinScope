package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;

/**
 * 작업자 여러 개의 실제 동시 실행 (테스트 전용 DB). 래치·배리어로 겹침을 만들고, 시간은 MutableClock으로만 움직인다(120초·15분 대기 없음).
 * 확인하는 것: 같은 사용자의 유효한 PROCESSING은 최대 1건, 다른 사용자는 병렬, 결과·다음 이벤트는 한 번만 반영,
 * 재선점·저장·실패 기록 경쟁에서 실패 횟수가 두 번 오르지 않음, 교착 없음, CSV 워커와 같이 돌아도 둘 다 끝남.
 * 외부 작업(call)은 선점 만료 때문에 두 번 실행될 수 있다 — 이 테스트는 "결과의 중복 반영이 없다"를 확인한다.
 */
class OutboxRelayConcurrencyIntegrationTest extends OutboxTestSupport {

    private static final OutboxEventType CLS = OutboxEventType.ClassificationRequested;

    @Autowired
    private ImportWorker importWorker;

    @Autowired
    private ImportFileStorage storage;

    @Autowired
    private ImportBatchRepository imports;

    private ExecutorService pool;
    private long deadlocksBefore;

    @BeforeEach
    void startPool() {
        pool = Executors.newFixedThreadPool(4);
        deadlocksBefore = deadlocks();
    }

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    private long deadlocks() {
        Long n = jdbcTemplate.queryForObject(
                "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
        return n == null ? 0 : n;
    }

    private int maxValidProcessingPerUser() {
        Integer n = jdbcTemplate.queryForObject("""
                SELECT COALESCE(max(c), 0)::int FROM (SELECT count(*) c FROM outbox_events
                 WHERE status = 'PROCESSING' AND locked_until > ? GROUP BY user_id) x
                """, Integer.class, Timestamp.from(clock.instant()));
        return n == null ? 0 : n;
    }

    @Test
    void threeRelaysNeverRunTheSameUserTwiceAtOnceButRunDifferentUsersInParallel() throws Exception {
        List<Long> users = List.of(user("u1@example.com"), user("u2@example.com"), user("u3@example.com"));
        for (int round = 0; round < 3; round++) {
            for (long u : users) {
                event(u, CLS);
            }
        }
        Map<Long, AtomicInteger> activePerUser = new ConcurrentHashMap<>();
        AtomicInteger activeTotal = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicBoolean sameUserOverlap = new AtomicBoolean();
        AtomicInteger maxDbProcessing = new AtomicInteger();
        CountDownLatch threeInParallel = new CountDownLatch(3);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            int mine = activePerUser.computeIfAbsent(e.userId(), k -> new AtomicInteger()).incrementAndGet();
            if (mine > 1) {
                sameUserOverlap.set(true);
            }
            maxActive.accumulateAndGet(activeTotal.incrementAndGet(), Math::max);
            maxDbProcessing.accumulateAndGet(maxValidProcessingPerUser(), Math::max);
            threeInParallel.countDown();
            try {
                threeInParallel.await(5, TimeUnit.SECONDS);   // 첫 묶음은 세 사용자가 동시에 call 안에 있게 한다
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            activeTotal.decrementAndGet();
            activePerUser.get(e.userId()).decrementAndGet();
            return "ok";
        };
        h.apply = (e, in, out) -> {
            marker("cls");
            return StageOutcome.completedWith(new StageOutcome.NextEvent(OutboxEventType.AnomalyCheckRequested,
                    "TEST", e.id(), Map.of("from", e.id())));
        };
        OutboxRelay relay = relay(h);
        CyclicBarrier start = new CyclicBarrier(3);
        List<Future<OutboxRelay.TickResult>> runs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            runs.add(pool.submit(() -> {
                start.await();
                return relay.runOnce();
            }));
        }
        int processed = 0;
        for (Future<OutboxRelay.TickResult> f : runs) {
            OutboxRelay.TickResult r = f.get(30, TimeUnit.SECONDS);
            processed += r.processed();
            assertThat(r.results()).containsOnly(OutboxRelay.Result.PUBLISHED);
        }
        // 같은 사용자의 남은 이벤트는 앞 polling 동안 건너뛰었을 수 있다 → 끝날 때까지 다시 돈다
        while (count("SELECT count(*)::int FROM outbox_events WHERE status = 'PENDING' AND event_type = ?", CLS.name()) > 0) {
            processed += relay.runOnce().processed();
        }

        assertThat(sameUserOverlap.get()).isFalse();
        assertThat(maxDbProcessing.get()).isLessThanOrEqualTo(1);
        assertThat(maxActive.get()).isEqualTo(3);   // 다른 사용자는 병렬
        assertThat(processed).isEqualTo(9);
        assertThat(new HashSet<>(h.appliedIds)).hasSize(9);
        assertThat(h.appliedIds).hasSize(9);       // 결과는 이벤트마다 한 번
        assertThat(markers()).isEqualTo(9);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'")).isEqualTo(9);
        assertThat(count("SELECT count(DISTINCT payload->>'from')::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'"))
                .isEqualTo(9);   // 다음 이벤트 중복 없음
        assertThat(deadlocks()).isEqualTo(deadlocksBefore);
    }

    @Test
    void sameUserEventsClaimedConcurrentlyYieldOnlyOneProcessingPerRound() throws Exception {
        long u = user("race@example.com");
        for (int i = 0; i < 5; i++) {
            event(u, CLS);
        }
        for (int round = 0; round < 10; round++) {
            CyclicBarrier barrier = new CyclicBarrier(3);
            List<Future<OutboxRepository.ClaimResult>> claims = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                claims.add(pool.submit(() -> {
                    barrier.await();
                    return claim(CLS);   // advisory lock 뒤에 최신 상태를 본다
                }));
            }
            int claimed = 0;
            for (Future<OutboxRepository.ClaimResult> f : claims) {
                if (f.get(10, TimeUnit.SECONDS) instanceof OutboxRepository.Claimed) {
                    claimed++;
                }
            }
            assertThat(claimed).as("round %d", round).isEqualTo(1);
            assertThat(maxValidProcessingPerUser()).isEqualTo(1);
            // 다음 라운드: 시간을 넘겨 만료시킨다(재선점 경쟁도 함께 확인)
            clock.set(clock.instant().plusSeconds(120));
        }
        assertThat(deadlocks()).isEqualTo(deadlocksBefore);
    }

    @Test
    void expiredEventReclaimedByThreeWorkersAtOnceGoesToExactlyOne() throws Exception {
        for (int i = 0; i < 10; i++) {
            long id = event(user("re" + i + "@example.com"), CLS);
            jdbcTemplate.update("""
                    UPDATE outbox_events SET status = 'PROCESSING', claim_token = ?, locked_until = ? WHERE id = ?
                    """, UUID.randomUUID(), Timestamp.from(clock.instant().minusSeconds(1)), id);
            CyclicBarrier barrier = new CyclicBarrier(3);
            List<Future<OutboxRepository.ClaimResult>> claims = new ArrayList<>();
            for (int w = 0; w < 3; w++) {
                claims.add(pool.submit(() -> {
                    barrier.await();
                    return claim(CLS);
                }));
            }
            Set<UUID> tokens = new HashSet<>();
            for (Future<OutboxRepository.ClaimResult> f : claims) {
                if (f.get(10, TimeUnit.SECONDS) instanceof OutboxRepository.Claimed c) {
                    tokens.add(c.event().token());
                }
            }
            assertThat(tokens).hasSize(1);
            assertThat(retryCount(id)).isEqualTo(1);   // 재선점 1회분만
            jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', claim_token = NULL, locked_until = NULL WHERE id = ?", id);
        }
    }

    @Test
    void reclaimWaitingOnASaveSkipsTheLockedRowAndTheLateSaveRollsBack() throws Exception {
        long id = event(user("save-race@example.com"), CLS);
        CountDownLatch inSave = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        FakeHandler a = new FakeHandler(CLS);
        a.apply = (e, in, out) -> {
            marker("a");
            inSave.countDown();
            try {
                proceed.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return StageOutcome.completedWith(new StageOutcome.NextEvent(OutboxEventType.AnomalyCheckRequested,
                    "TEST", 1, Map.of("by", "a")));
        };
        Future<OutboxRelay.TickResult> first = pool.submit(() -> relay(a).runOnce());
        assertThat(inSave.await(10, TimeUnit.SECONDS)).isTrue();

        clock.set(T0.plusSeconds(300));   // A의 선점이 저장 중에 만료
        // A가 행을 FOR UPDATE로 쥐고 있어 다른 작업자는 기다리지 않고 건너뛴다(SKIP LOCKED)
        assertThat(pool.submit(() -> claim(CLS)).get(10, TimeUnit.SECONDS)).isInstanceOf(OutboxRepository.Empty.class);
        proceed.countDown();

        assertThat(first.get(10, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.FAILED);
        assertThat(markers()).isZero();                       // A의 결과는 롤백
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isEqualTo(1);

        clock.set(T0.plusSeconds(310));
        FakeHandler b = new FakeHandler(CLS);
        b.apply = (e, in, out) -> {
            marker("b");
            return StageOutcome.completed();
        };
        relay(b).runOnce();
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(markers()).isEqualTo(1);
    }

    @Test
    void failureRecordRacingAReclaimIncrementsTheRetryCountOnlyOnce() throws Exception {
        for (int round = 0; round < 15; round++) {
            long id = event(user("fr" + round + "@example.com"), CLS);
            ClaimedEvent mine = claimed(CLS);
            clock.set(clock.instant().plusSeconds(121));   // mine 만료
            CyclicBarrier barrier = new CyclicBarrier(2);
            OutboxFailurePolicy.Fail f = new OutboxFailurePolicy.Fail(OutboxErrorCode.TIMEOUT, "TIMEOUT",
                    java.time.Duration.ZERO);
            Future<Boolean> failure = pool.submit(() -> {
                barrier.await();
                return tx.execute(s -> repository.recordFailure(mine, policy, f));
            });
            Future<OutboxRepository.ClaimResult> reclaim = pool.submit(() -> {
                barrier.await();
                return claim(CLS);
            });
            boolean failed = failure.get(10, TimeUnit.SECONDS);
            boolean reclaimed = reclaim.get(10, TimeUnit.SECONDS) instanceof OutboxRepository.Claimed;
            assertThat(failed ^ reclaimed).as("round %d: exactly one wins", round).isTrue();
            assertThat(retryCount(id)).as("round %d", round).isEqualTo(1);
            jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', claim_token = NULL, locked_until = NULL WHERE id = ?", id);
        }
        assertThat(deadlocks()).isEqualTo(deadlocksBefore);
    }

    @Test
    void csvImportWorkerFinishesWhileRelaysProcessTheSameUsersEvents() throws Exception {
        long u = user("csv@example.com");
        for (int i = 0; i < 6; i++) {
            event(u, CLS);
        }
        String csv = "Date,Description,Amount,Transaction Type,Category,Account Name\n"
                + "09/01/2019,Shop A,10.00,debit,Shopping,Platinum Card\n"
                + "09/02/2019,Shop B,12.50,debit,Shopping,Platinum Card\n";
        String file = storage.write(csv.getBytes(StandardCharsets.UTF_8));
        long importId = imports.insertPending(u, "KAGGLE_SAMPLE", "f.csv", "a".repeat(64), new BigDecimal("1345"), file,
                clock.instant());
        FakeHandler h = new FakeHandler(CLS);
        h.apply = (e, in, out) -> {
            // relay 저장도 users 행을 잠그는 실제 처리기와 같은 순서(⓪ outbox → ① users)를 흉내 낸다
            jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", Long.class, e.userId());
            marker("cls");
            return StageOutcome.completed();
        };
        OutboxRelay relay = relay(h);
        CyclicBarrier start = new CyclicBarrier(3);
        Future<Integer> worker = pool.submit(() -> {
            start.await();
            return importWorker.drain();
        });
        List<Future<OutboxRelay.TickResult>> relays = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            relays.add(pool.submit(() -> {
                start.await();
                return relay.runOnce();
            }));
        }
        assertThat(worker.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        for (Future<OutboxRelay.TickResult> f : relays) {
            f.get(30, TimeUnit.SECONDS);
        }
        while (relay.runOnce().processed() > 0) {
            // 남은 이벤트 처리 (적재가 새로 기록한 ClassificationRequested 포함)
        }
        storage.deleteQuietly(file);   // 테스트 전용 저장 폴더(build/test-import-storage)만 쓴다
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches WHERE id = ?", String.class, importId))
                .isEqualTo("COMPLETED");
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status <> 'PUBLISHED'")).isZero();
        assertThat(markers()).isEqualTo(7);   // 기존 6 + 적재가 만든 1
        assertThat(deadlocks()).isEqualTo(deadlocksBefore);
    }
}
