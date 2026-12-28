package com.soloproject.backend.global.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.MutableClock;

/**
 * PX X2 요청 제한 동시성 (SPEC §10.3 Q2, AGENTS §9.5 요청 제한 동시성). 시작은 {@link CyclicBarrier}로 맞추고 중간 지점은
 * {@link CountDownLatch}로 제어한다. 시각은 고정해 창 경계가 끼어들지 않게 한다. DB 없음.
 */
class RateLimiterConcurrencyUnitTest {

    private static final Instant T0 = Instant.parse("2026-12-10T00:00:00Z");
    private static final int THREADS = 32;

    private final MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
    private final ExecutorService pool = Executors.newFixedThreadPool(THREADS);

    @AfterEach
    void shutdown() throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private <T> List<T> runAll(int tasks, Callable<T> task) throws Exception {
        CyclicBarrier start = new CyclicBarrier(Math.min(tasks, THREADS));
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            futures.add(pool.submit(() -> {
                if (tasks <= THREADS) {
                    start.await(10, TimeUnit.SECONDS);
                }
                return task.call();
            }));
        }
        List<T> out = new ArrayList<>();
        for (Future<T> f : futures) {
            out.add(f.get(30, TimeUnit.SECONDS));
        }
        return out;
    }

    @Test
    void concurrentRequestsNeverExceedTheLimitInOneWindow() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        for (int round = 0; round < 20; round++) {
            List<Boolean> results = runAll(THREADS,
                    () -> limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "10.0.0.1").allowed());
            assertThat(results.stream().filter(b -> b)).as("round " + round).hasSize(10);
            assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_IP, "10.0.0.1")).isEqualTo(10);
            clock.advance(Duration.ofMinutes(1));
        }
    }

    @Test
    void concurrentEndpointTotalNeverExceeds120() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        List<Boolean> results = runAll(400, () -> limiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null).allowed());
        assertThat(results.stream().filter(b -> b)).hasSize(120);
    }

    @Test
    void sameKeyCreatedConcurrentlyReservesOneSlot() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        for (int round = 0; round < 50; round++) {
            String key = "same-" + round;
            runAll(THREADS, () -> limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, key));
            assertThat(limiter.hasKey(RateLimitPolicy.LOGIN_FAILURE_EMAIL, key)).isTrue();
        }
        assertThat(limiter.trackedKeyCount()).isEqualTo(50).isEqualTo(limiter.keyedEntries());
    }

    @Test
    void tenThousandCapIsNeverExceededByConcurrentNewKeysAndExtraKeysGoToOverflow() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        AtomicInteger seq = new AtomicInteger();
        List<RateLimitDecision> results = runAll(12_000,
                () -> limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "user" + seq.incrementAndGet()));
        assertThat(limiter.trackedKeyCount()).isEqualTo(FixedWindowRateLimiter.MAX_KEYS);
        assertThat(limiter.keyedEntries()).isEqualTo(FixedWindowRateLimiter.MAX_KEYS);
        long normal = results.stream().filter(d -> d.allowed() && !d.reservation().overflow()).count();
        long overflowAllowed = results.stream().filter(d -> d.allowed() && d.reservation().overflow()).count();
        long denied = results.stream().filter(d -> !d.allowed()).count();
        assertThat(normal).isEqualTo(10_000);
        assertThat(overflowAllowed).isEqualTo(5);   // overflow 버킷도 정책 한도(5) 그대로
        assertThat(denied).isEqualTo(2_000 - 5);
        assertThat(limiter.fixedEntries()).isEqualTo(16);   // overflow가 맵을 늘리지 않는다 (2026-12-24: 정책 12 → 13개, 2026-12-26: 13 → 14개, 2026-12-28: 14 → 16개)
    }

    @Test
    void purgeRacingWithRefreshOfTheSameKeyNeverDropsAFreshBucketOrDoubleDecrements() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        for (int round = 0; round < 200; round++) {
            String key = "k" + round;
            limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, key);
            clock.advance(Duration.ofMinutes(1));   // 기존 버킷 만료
            CyclicBarrier start = new CyclicBarrier(3);
            Future<?> purge1 = pool.submit(() -> {
                start.await();
                return limiter.purgeExpired();
            });
            Future<?> purge2 = pool.submit(() -> {
                start.await();
                return limiter.purgeExpired();
            });
            Future<RateLimitDecision> refresh = pool.submit(() -> {
                start.await();
                return limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, key);
            });
            purge1.get(10, TimeUnit.SECONDS);
            purge2.get(10, TimeUnit.SECONDS);
            assertThat(refresh.get(10, TimeUnit.SECONDS).allowed()).isTrue();
            // 결과가 어느 순서든: 새 창 버킷(1)이 남아 있고, 키 수 = 실제 항목 수
            assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_IP, key)).isEqualTo(1);
            assertThat(limiter.hasKey(RateLimitPolicy.LOGIN_IP, key)).isTrue();
            assertThat(limiter.trackedKeyCount()).isEqualTo(limiter.keyedEntries()).isEqualTo(1);
            limiter.clear();
        }
    }

    @Test
    void removalAndReRegistrationOfTheSameKeyKeepTheCountConsistent() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock, 64);
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 64; i++) {
                limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "r" + i);
            }
            clock.advance(Duration.ofMinutes(1));
            // 포화 상태에서 같은 키들을 다시 등록(포화 경로의 정리)과 주기 정리가 겹친다
            List<Object> ignored = runAll(THREADS, () -> {
                for (int i = 0; i < 64; i++) {
                    limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "r" + i);
                    if (i % 16 == 0) {
                        limiter.purgeExpired();
                    }
                }
                return null;
            });
            assertThat(ignored).hasSize(THREADS);
            assertThat(limiter.trackedKeyCount()).isEqualTo(limiter.keyedEntries());
            assertThat(limiter.trackedKeyCount()).isLessThanOrEqualTo(64);
        }
    }

    @Test
    void creationFailuresUnderContentionRestoreEveryReservation() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock, 1000);
        AtomicInteger calls = new AtomicInteger();
        limiter.beforeCreate(() -> {
            if (calls.incrementAndGet() % 2 == 0) {
                throw new IllegalStateException("injected");
            }
        });
        AtomicInteger seq = new AtomicInteger();
        List<Boolean> created = runAll(600, () -> {
            try {
                return limiter.tryAcquire(RateLimitPolicy.LOGIN_IP, "c" + seq.incrementAndGet()).allowed();
            } catch (IllegalStateException e) {
                return false;
            }
        });
        int ok = (int) created.stream().filter(b -> b).count();
        assertThat(limiter.trackedKeyCount()).isEqualTo(ok).isEqualTo(limiter.keyedEntries());
    }

    @Test
    void concurrentReleasesOfOneReservationDecrementOnce() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com");
        }
        RateLimitReservation r = limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com").reservation();
        List<Boolean> released = runAll(THREADS, () -> limiter.release(r));
        assertThat(released.stream().filter(b -> b)).hasSize(1);
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "a@example.com")).isEqualTo(3);
    }

    @Test
    void reservationsAndReleasesUnderContentionNeverLetMoreThanFiveFailuresThrough() throws Exception {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
        // 동시에 들어온 로그인 시도: 예약에 성공한 것만 "BCrypt"까지 간다. 모두 실패로 끝나면 되돌리지 않는다
        AtomicInteger reachedExpensiveStep = new AtomicInteger();
        runAll(THREADS, () -> {
            RateLimitDecision d = limiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL, "victim@example.com");
            if (d.allowed()) {
                reachedExpensiveStep.incrementAndGet();
            }
            return null;
        });
        assertThat(reachedExpensiveStep.get()).isEqualTo(5);
    }
}
