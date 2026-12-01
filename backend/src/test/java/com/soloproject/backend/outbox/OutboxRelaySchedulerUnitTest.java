package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** {@link OutboxRelayScheduler}와 전용 실행기: 중복 제출 방지, 작업자 수 상한, 대기 큐 없음, 종료 (DB 없음) */
class OutboxRelaySchedulerUnitTest {

    private static OutboxProperties workers(int n) {
        OutboxProperties d = OutboxProperties.defaults();
        return new OutboxProperties(true, d.pollInterval(), d.maxPerTick(), d.lease(), d.leaseCap(), n, d.maxFailures(),
                d.maxReschedules(), d.backoffBase(), d.backoffMax(), d.circuitOpenDelay(), d.circuitOpenJitter(),
                Duration.ofSeconds(2));
    }

    /**
     * 실행 중에는 다시 넣지 않고, 끝난 뒤에는 다음 polling에서 정확히 한 번 다시 넣는다.
     * <p>
     * 타이밍 (2026-12-01 안정화): 작업이 끝나면 래퍼의 finally가 칸 표시를 먼저 지우고, 그 뒤에 같은 스레드가 실행기로 돌아가
     * 다음 작업을 기다린다. 스레드 1개·큐 0 실행기에서는 그 사이의 제출이 거절되고(칸은 다시 비워짐) 운영 코드는 다음 polling에서
     * 다시 시도한다. 그래서 "칸이 비면 즉시 1"이 아니라 "제한 시간 안의 재시도(polling)로 정확히 한 번"을 검증한다.
     */
    @Test
    void doesNotResubmitWhileThePreviousTickIsStillRunning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        ThreadPoolTaskExecutor executor = OutboxRelayConfig.relayExecutor(workers(1));
        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(() -> {
            if (runs.incrementAndGet() == 1) {
                started.countDown();
                await(release);                                            // 첫 작업은 테스트가 놓을 때까지 실행 중
            } else {
                secondStarted.countDown();
            }
        }, executor, 1);
        try {
            // 1) 앞 작업이 실제로 실행 중: 몇 번을 다시 불러도 넣지 않고, 두 번째 작업도 실행되지 않는다
            assertThat(scheduler.submitIdleWorkers()).isEqualTo(1);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 5; i++) {
                assertThat(scheduler.submitIdleWorkers()).isZero();
            }
            assertThat(scheduler.activeWorkers()).isEqualTo(1);
            assertThat(executor.getThreadPoolExecutor().getQueue()).isEmpty();   // 큐에 쌓이지 않음
            assertThat(runs.get()).isEqualTo(1);

            // 2) 앞 작업이 끝난 뒤: 다음 polling(제한 시간 안의 재시도)에서 정확히 한 번 넣는다
            release.countDown();
            waitUntil(() -> scheduler.activeWorkers() == 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int submitted = 0;
            while (submitted == 0) {
                submitted = scheduler.submitIdleWorkers();                  // 거절이면 0이고 칸은 비워진 채 남는다
                if (submitted == 0) {
                    assertThat(scheduler.activeWorkers()).isZero();
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("not resubmitted after the previous tick finished");
                    }
                    Thread.sleep(10);
                }
            }
            assertThat(submitted).isEqualTo(1);
            assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
            waitUntil(() -> scheduler.activeWorkers() == 0);
            assertThat(runs.get()).as("the follow-up tick ran exactly once").isEqualTo(2);
        } finally {
            release.countDown();
            scheduler.close();
        }
    }

    @Test
    void activeWorkersNeverExceedTheConfiguredCount() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        ThreadPoolTaskExecutor executor = OutboxRelayConfig.relayExecutor(workers(2));
        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(() -> {
            maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
            await(release);
            concurrent.decrementAndGet();
        }, executor, 2);

        assertThat(scheduler.submitIdleWorkers()).isEqualTo(2);
        for (int i = 0; i < 5; i++) {
            assertThat(scheduler.submitIdleWorkers()).isZero();
        }
        waitUntil(() -> concurrent.get() == 2);
        assertThat(executor.getMaxPoolSize()).isEqualTo(2);
        assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isZero();   // 대기 큐 없음
        release.countDown();
        waitUntil(() -> scheduler.activeWorkers() == 0);
        assertThat(maxConcurrent.get()).isEqualTo(2);
        scheduler.close();
    }

    @Test
    void failingTickReleasesTheSlotAndCloseStopsTheExecutor() throws Exception {
        ThreadPoolTaskExecutor executor = OutboxRelayConfig.relayExecutor(workers(1));
        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(() -> {
            throw new IllegalStateException("tick failed");
        }, executor, 1);
        assertThat(scheduler.submitIdleWorkers()).isEqualTo(1);
        waitUntil(() -> scheduler.activeWorkers() == 0);

        scheduler.close();
        assertThat(executor.getThreadPoolExecutor().isShutdown()).isTrue();
        assertThat(scheduler.submitIdleWorkers()).isZero();   // 종료 뒤에는 거절되고 칸은 비워 둔다
        assertThat(scheduler.activeWorkers()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met in time");
            }
            Thread.sleep(10);
        }
    }
}
