package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.account.withdrawal.WithdrawalWriter;

/**
 * 통합 테스트 (PY Y3, 설계 §7.2 #18·#19, §7.4): Outbox relay와 회원 탈퇴 쓰기 트랜잭션의 실제 경쟁. 처리기는 테스트 전용 가짜이고 결과 흔적은
 * 사용자와 무관한 {@code processed_events}에 남긴다. 탈퇴는 HTTP·BCrypt를 거치지 않고 쓰기 트랜잭션({@link WithdrawalWriter})을 직접
 * 부른다(사용자 행의 해시 'x'를 이미 확인한 것으로 넘긴다). 확인하는 것은 잠금 순서와 결과다.
 * <ul>
 *   <li>#18 선점 뒤 Analytics 호출 중 탈퇴: 저장 ⓪ 선점 확인이 LOST → 결과·다음 이벤트 0, 실패 기록 0</li>
 *   <li>#19 저장 트랜잭션 진행 중 탈퇴: 탈퇴가 ⓪ outbox 행 잠금에서 기다린 뒤 진행하고, 저장 결과(다음 이벤트)도 함께 삭제</li>
 * </ul>
 */
class WithdrawalRelayRaceY3IntegrationTest extends OutboxTestSupport {

    private static final OutboxEventType CLS = OutboxEventType.ClassificationRequested;
    private static final OutboxEventType ANO = OutboxEventType.AnomalyCheckRequested;

    @Autowired private WithdrawalWriter withdrawalWriter;

    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseAll() {
        release.countDown();
    }

    private long userRows(long userId) {
        return count("SELECT count(*)::int FROM outbox_events WHERE user_id = ?", userId)
                + count("SELECT count(*)::int FROM users WHERE id = ?", userId);
    }

    @Test
    void scenario18WithdrawalDuringTheAnalyticsCallMakesTheLateSaveLost() {
        long u = user("y3-relay18@example.com");
        long id = event(u, CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            withdrawalWriter.withdraw(u, 0, "x", null);                         // 호출 중(트랜잭션 밖) 탈퇴 커밋
            return "late";
        };
        h.apply = (e, in, out) -> {
            marker("y3-18");
            return StageOutcome.completedWith(new StageOutcome.NextEvent(ANO, "TRANSACTION", 1, Map.of("trigger", "CLASSIFIED")));
        };

        OutboxRelay.TickResult r = relay(h).runOnce();

        assertThat(r.results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(h.applies.get()).isZero();
        assertThat(markers()).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isZero();   // 원 이벤트는 CASCADE, 다음 이벤트 없음
        assertThat(userRows(u)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE id = ?", id)).isZero();
        assertThat(relay(h).runOnce().processed()).isZero();                    // 다시 처리할 것이 없다
    }

    @Test
    void scenario19WithdrawalWaitsForAnInFlightSaveAndThenDeletesItsResultToo() throws Exception {
        long u = user("y3-relay19@example.com");
        event(u, CLS);
        CountDownLatch inApply = new CountDownLatch(1);
        AtomicLong relayPid = new AtomicLong();
        FakeHandler h = new FakeHandler(CLS);
        h.apply = (e, in, out) -> {
            relayPid.set(jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Long.class));
            marker("y3-19");
            inApply.countDown();
            try {
                assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            return StageOutcome.completedWith(new StageOutcome.NextEvent(ANO, "TRANSACTION", 1, Map.of("trigger", "CLASSIFIED")));
        };
        CompletableFuture<OutboxRelay.TickResult> relayRun = CompletableFuture.supplyAsync(() -> relay(h).runOnce());
        assertThat(inApply.await(30, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<WithdrawalWriter.Result> w = CompletableFuture.supplyAsync(() -> withdrawalWriter.withdraw(u, 0, "x", null));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (count("SELECT count(*)::int FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' "
                + "AND ?::int = ANY (pg_blocking_pids(pid))", relayPid.get()) < 1) {
            assertThat(System.nanoTime()).as("withdrawal should wait on the relay save transaction").isLessThan(deadline);
            Thread.onSpinWait();
        }
        release.countDown();

        assertThat(relayRun.get(30, TimeUnit.SECONDS).results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        w.get(30, TimeUnit.SECONDS);
        assertThat(markers()).isOne();                                           // 사용자와 무관한 흔적만 남는다
        assertThat(userRows(u)).isZero();                                         // 원 이벤트와 저장된 다음 이벤트 모두 삭제
        assertThat(count("SELECT count(*)::int FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL' AND target_id = ?", u)).isOne();
    }
}
