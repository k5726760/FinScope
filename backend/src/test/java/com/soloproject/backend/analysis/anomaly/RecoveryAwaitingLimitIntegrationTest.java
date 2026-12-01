package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;
import com.soloproject.backend.recovery.RecoveryRepository;

/**
 * AWAITING_FORECAST 확인 요청 상한과 SUPERSEDED 근거 (P5 5-8 보완).
 * <ul>
 *   <li>확인용 FORECAST는 root 전체에서 최대 2회이고, 새 attempt·재예약에서 초기화되지 않는다.</li>
 *   <li>확인용 FORECAST 자체가 DEAD가 되면 기존 복구 시도 정책(attempt + 1, 최대 3)으로 이어진다.</li>
 *   <li>같은 AWAITING을 두 스윕이 동시에 확인해도 확인 요청은 1건이다(이벤트 생성·활성 이벤트·횟수가 한 트랜잭션).</li>
 *   <li>AWAITING 때 버전 이상이지만 지금 버전보다 오래된 스냅샷은 SUPERSEDED 근거가 아니다.</li>
 * </ul>
 */
class RecoveryAwaitingLimitIntegrationTest extends RecoveryTestSupport {

    private long firstFood(long u) {
        return jdbcTemplate.queryForObject("SELECT min(id) FROM transactions WHERE user_id = ?", Long.class, u);
    }

    /** CLASSIFY DEAD → 복구 이벤트 생성 (IN_PROGRESS) */
    private UUID inProgress(OutboxRelay relay, long u) {
        long e0 = classifyEvent(u, firstFood(u));
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        sw.failClassify = false;
        return root;
    }

    private void discardForecasts(long u, AtomicInteger times) {
        sw.beforeCall = stage -> {
            if ("forecast".equals(stage) && times.getAndDecrement() > 0) {
                jdbcTemplate.update("UPDATE users SET analysis_version = analysis_version + 1 WHERE id = ?", u);
            }
        };
    }

    @Test
    void aDeadConfirmationForecastUsesTheAttemptPolicyAndTheRootWideRequestCountIsNeverReset() {
        long u = analysedUser("l1@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
        assertThat(row(root).attempt()).isEqualTo(1);

        clock.set(row(root).nextAttemptAt());
        assertThat(sweepOnce().followUps()).isEqualTo(1);                        // 확인 요청 1
        long follow = chain(root).getLast();
        assertThat(row(root).forecastRequests()).isEqualTo(1);
        assertThat(row(root).activeEventId()).isEqualTo(eventId(follow));
        assertThat(payload(follow).get("_relay").get("recovery").get("attempt").asInt()).isEqualTo(1);

        sw.failForecast = true;                                                   // 확인용 FORECAST 자체가 DEAD
        runUntilDead(relay, follow);
        sw.failForecast = false;
        sweepOnce();                                                              // 발견: 같은 root 체인의 실패
        RecoveryRepository.Row w = row(root);
        assertThat(w.status()).isEqualTo("WAITING");
        assertThat(w.currentDeadEventId()).isEqualTo(eventId(follow));
        assertThat(w.forecastRequests()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(1);   // 새 root를 만들지 않는다

        clock.set(w.nextAttemptAt());
        assertThat(sweepOnce().started()).isEqualTo(1);                          // attempt 2 (복구 시도 소비)
        assertThat(row(root).attempt()).isEqualTo(2);
        assertThat(row(root).forecastRequests()).isEqualTo(1);                   // 새 attempt에서 초기화되지 않는다
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
        assertThat(row(root).forecastRequests()).isEqualTo(1);

        clock.set(row(root).nextAttemptAt());
        assertThat(sweepOnce().followUps()).isEqualTo(1);                        // 확인 요청 2 (root 전체 기준 마지막)
        assertThat(row(root).forecastRequests()).isEqualTo(2);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
        clock.set(row(root).nextAttemptAt());
        int events = count("SELECT count(*) FROM outbox_events");
        assertThat(sweepOnce().followUps()).isZero();                            // 소진: 자동 재요청 끝, 근거 확인만
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);
        assertThat(row(root).status()).isEqualTo("AWAITING_FORECAST");
        assertThat(row(root).attempt()).isEqualTo(2);
        assertThat(integrity.state(u).forecastRefreshFailed()).isTrue();
    }

    @Test
    void twoSweepsConfirmingTheSameAwaitingRootCreateExactlyOneConfirmationRequest() throws Exception {
        long u = analysedUser("l2@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        clock.set(row(root).nextAttemptAt());
        int before = count("SELECT count(*) FROM outbox_events WHERE event_type = 'ForecastRequested'");
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<DeadEventRecoverySweep.RunResult>> f = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                DeadEventRecoverySweep s = sweep();
                f.add(pool.submit(() -> {
                    go.await();
                    return s.runOnce(0, 0, 500);
                }));
            }
            go.countDown();
            int followUps = 0;
            for (Future<DeadEventRecoverySweep.RunResult> x : f) {
                followUps += x.get(60, TimeUnit.SECONDS).followUps();
            }
            assertThat(followUps).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'ForecastRequested'"))
                .isEqualTo(before + 1);
        assertThat(row(root).forecastRequests()).isEqualTo(1);
        assertThat(row(root).activeEventId()).isEqualTo(eventId(chain(root).getLast()));
    }

    @Test
    void aSnapshotAtOrAboveTheAwaitingVersionsButOlderThanTheCurrentVersionsIsNotSupersededEvidence() {
        long u = analysedUser("l3@example.com");
        OutboxRelay relay = fullRelay();
        UUID root = inProgress(relay, u);
        discardForecasts(u, new AtomicInteger(1));
        drainAll(relay);
        RecoveryRepository.Row a = row(root);
        assertThat(a.status()).isEqualTo("AWAITING_FORECAST");
        clock.advance(java.time.Duration.ofMinutes(1));
        forecastEvent(u);
        sw.beforeCall = s -> { };
        drainAll(relay);                                                          // AWAITING 뒤, AWAITING 버전 이상의 정상 스냅샷
        long snapLedger = jdbcTemplate.queryForObject("SELECT ledger_version FROM monthly_pattern_snapshots "
                + "WHERE user_id = ?", Long.class, u);
        assertThat(snapLedger).isGreaterThanOrEqualTo(a.awaitLedger());
        // 그 뒤 원장 버전만 올라가고 새 스냅샷이 없는 상태 (대기 분석 없음, 미해결 없음 fixture)
        jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
        clock.set(row(root).nextAttemptAt().plusSeconds(1));
        DeadEventRecoverySweep.RunResult r = sweepOnce();
        assertThat(r.completed()).isZero();                                       // 오래된 스냅샷으로 SUPERSEDED 처리하지 않는다
        assertThat(r.followUps()).isEqualTo(1);
        drainAll(relay);                                                          // 지금 버전으로 다시 계산
        assertThat(row(root).status()).isEqualTo("COMPLETED");
        assertThat(row(root).forecastResult()).isEqualTo("SAVED");
        assertThat(jdbcTemplate.queryForObject("SELECT ledger_version FROM monthly_pattern_snapshots WHERE user_id = ?",
                Long.class, u)).isEqualTo(snapLedger + 1);
    }
}
