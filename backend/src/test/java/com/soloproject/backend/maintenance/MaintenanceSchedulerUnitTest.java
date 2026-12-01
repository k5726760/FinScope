package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 전용 실행기·실행 중 표시 (P5 5-8 M13): 중복 제출, 큐 포화, 작업 예외 뒤 다시 실행 가능, 시간 예산 */
class MaintenanceSchedulerUnitTest {

    private static MaintenanceProperties props(int queue, Duration budget) {
        return new MaintenanceProperties(true, budget, queue,
                new MaintenanceProperties.Recovery(Duration.ofMinutes(10), 500, 100, 500),
                new MaintenanceProperties.Safety(2000, 500, 200, 500),
                new MaintenanceProperties.Idempotency(1000, 100), new MaintenanceProperties.Uploads(10000),
                new MaintenanceProperties.Published(Duration.ofDays(30), 1000, 50),
                new MaintenanceProperties.Snapshots(1000));
    }

    @Test
    void aJobIsNotSubmittedTwiceAndAFullQueueOrAFailureNeverLeavesTheFlagSet() throws Exception {
        MaintenanceProperties p = props(1, Duration.ofMinutes(5));
        ThreadPoolTaskExecutor executor = MaintenanceConfig.executor(p);
        MaintenanceScheduler s = new MaintenanceScheduler(p, executor, null, null, null, null, null, null);
        try {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            assertThat(s.submit("a", t -> {
                started.countDown();
                await(release);
            })).isTrue();
            started.await(5, TimeUnit.SECONDS);
            assertThat(s.submit("a", t -> { })).isFalse();                              // 실행 중인 같은 작업
            CountDownLatch bRan = new CountDownLatch(1);
            assertThat(s.submit("b", t -> bRan.countDown())).isTrue();                   // 큐 1칸
            assertThat(s.submit("b", t -> { })).isFalse();                              // 큐에서 기다리는 같은 작업
            assertThat(s.submit("c", t -> { })).isFalse();                              // 큐 포화 → 거절
            assertThat(s.isRunning("c")).isFalse();                                     // 표시가 남지 않는다
            release.countDown();
            assertThat(bRan.await(5, TimeUnit.SECONDS)).isTrue();
            waitIdle(s, "a");
            waitIdle(s, "b");
            AtomicInteger runs = new AtomicInteger();
            assertThat(s.submit("a", t -> {
                runs.incrementAndGet();
                throw new IllegalStateException("boom");
            })).isTrue();
            waitIdle(s, "a");
            assertThat(s.submit("a", t -> runs.incrementAndGet())).isTrue();           // 예외 뒤에도 다시 실행
            waitIdle(s, "a");
            assertThat(runs.get()).isEqualTo(2);
        } finally {
            s.close();
        }
    }

    @Test
    void theTimeBudgetIsHandedToTheJob() throws Exception {
        MaintenanceProperties p = props(4, Duration.ofMillis(50));
        MaintenanceScheduler s = new MaintenanceScheduler(p, MaintenanceConfig.executor(p), null, null, null, null, null,
                null);
        try {
            AtomicInteger loops = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);
            s.submit("budget", t -> {
                while (t.getAsBoolean()) {
                    loops.incrementAndGet();
                    sleep(5);
                }
                done.countDown();
            });
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();                       // 예산이 끝나면 멈춘다
            assertThat(loops.get()).isPositive();
        } finally {
            s.close();
        }
    }

    @Test
    void retentionMustOutliveTheSafetyBatchRepeatWindow() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new MaintenanceProperties(false, Duration.ofMinutes(5),
                16, new MaintenanceProperties.Recovery(Duration.ofMinutes(10), 500, 100, 500),
                new MaintenanceProperties.Safety(2000, 500, 200, 500), new MaintenanceProperties.Idempotency(1000, 100),
                new MaintenanceProperties.Uploads(10000), new MaintenanceProperties.Published(Duration.ofDays(28), 1000, 50),
                new MaintenanceProperties.Snapshots(1000))).isInstanceOf(IllegalArgumentException.class);
    }

    private static void waitIdle(MaintenanceScheduler s, String name) throws InterruptedException {
        for (int i = 0; i < 200 && s.isRunning(name); i++) {
            Thread.sleep(10);
        }
        assertThat(s.isRunning(name)).isFalse();
    }

    private static void await(CountDownLatch l) {
        try {
            l.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
