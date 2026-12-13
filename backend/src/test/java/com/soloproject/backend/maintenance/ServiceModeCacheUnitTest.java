package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 점검 상태 캐시 (SPEC §10.7 Q4, PX X9 E8). DB·Spring 없이 조회 함수와 조절 가능한 시계로 경계를 확인한다(긴 sleep 없음).
 */
class ServiceModeCacheUnitTest {

    private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");

    /** 테스트가 직접 움직이는 시계 */
    static final class TestClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(T0);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }
    }

    /** 결과를 바꿀 수 있고 호출 횟수를 세는 조회 */
    static final class FakeLookup implements ServiceModeCache.Lookup {
        final AtomicInteger calls = new AtomicInteger();
        volatile Supplier<Optional<ServiceModeRow>> result = Optional::empty;

        @Override
        public Optional<ServiceModeRow> find() {
            calls.incrementAndGet();
            return result.get();
        }

        void returns(ServiceModeRow row) {
            result = () -> Optional.of(row);
        }

        void fails() {
            result = () -> {
                throw new IllegalStateException("db down");
            };
        }

        void missing() {
            result = Optional::empty;
        }
    }

    private final TestClock clock = new TestClock();
    private final FakeLookup lookup = new FakeLookup();
    private final ServiceModeCache cache = new ServiceModeCache(lookup, clock);

    static ServiceModeRow row(boolean enabled, long version) {
        return new ServiceModeRow(enabled, enabled ? "점검" : null, null, null, T0, version);
    }

    @AfterEach
    void clearSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void ttlIsThreeSecondsFromTheLastGoodReadStart() {
        lookup.returns(row(false, 0));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.OFF);
        assertThat(lookup.calls).hasValue(1);
        lookup.returns(row(true, 1));
        clock.advance(Duration.ofMillis(2_999));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.OFF);   // 3초 미만: 조회 없음
        assertThat(lookup.calls).hasValue(1);
        clock.advance(Duration.ofMillis(1));
        ServiceModeStatus s = cache.current();                            // 정확히 3초: 다시 조회
        assertThat(s.mode()).isEqualTo(ServiceMode.ON);
        assertThat(s.checkedAt()).isEqualTo(T0.plusSeconds(3));
        assertThat(lookup.calls).hasValue(2);
    }

    @Test
    void failureUsesTheLastGoodValueUpToThirtySecondsThenUnknown() {
        lookup.returns(row(true, 4));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.ON);
        lookup.fails();
        clock.advance(Duration.ofSeconds(3));
        ServiceModeStatus s = cache.current();
        assertThat(s.mode()).isEqualTo(ServiceMode.ON);
        assertThat(s.checkedAt()).isEqualTo(T0);                           // 실패는 마지막 정상 조회 시각을 갱신하지 않는다
        clock.advance(Duration.ofSeconds(27));                             // 정확히 30초: 아직 정상값
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.ON);
        clock.advance(Duration.ofMillis(1));                               // 30초 초과: UNKNOWN
        ServiceModeStatus u = cache.current();
        assertThat(u.mode()).isEqualTo(ServiceMode.UNKNOWN);
        assertThat(u.row()).isNull();
        assertThat(u.checkedAt()).isEqualTo(T0);
        int calls = lookup.calls.get();
        cache.current();
        assertThat(lookup.calls.get()).isEqualTo(calls + 1);                // UNKNOWN이면 매 요청 다시 시도한다(정상값이 없으므로 TTL 없음)
        lookup.returns(row(false, 5));                                     // 복구
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.OFF);
    }

    @Test
    void unknownIsNotOffAndOffIsOnlyAfterAGoodRead() {
        lookup.fails();
        ServiceModeStatus s = cache.current();                             // 기동 직후 실패: 정상값 없음
        assertThat(s.mode()).isEqualTo(ServiceMode.UNKNOWN).isNotEqualTo(ServiceMode.OFF);
        assertThat(s.checkedAt()).isNull();
        lookup.missing();                                                  // 행 없음도 실패와 같다
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.UNKNOWN);
        assertThat(cache.current().checkedAt()).isNull();
    }

    @Test
    void missingRowAfterAGoodReadDoesNotRefreshTheTime() {
        lookup.returns(row(false, 2));
        cache.current();
        lookup.missing();
        clock.advance(Duration.ofSeconds(10));
        ServiceModeStatus s = cache.current();
        assertThat(s.mode()).isEqualTo(ServiceMode.OFF);
        assertThat(s.checkedAt()).isEqualTo(T0);
        clock.advance(Duration.ofSeconds(21));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.UNKNOWN);
    }

    @Test
    void lowerVersionNeverReplacesHigherAndSameVersionNeverMovesTimeBack() {
        cache.offer(row(true, 7), T0.plusSeconds(10));
        cache.offer(row(false, 6), T0.plusSeconds(20));                   // 낮은 버전: 무시
        cache.offer(row(true, 7), T0.plusSeconds(5));                     // 같은 버전, 더 이른 시각: 무시
        clock.advance(Duration.ofSeconds(11));
        ServiceModeStatus s = cache.current();
        assertThat(s.mode()).isEqualTo(ServiceMode.ON);
        assertThat(s.row().version()).isEqualTo(7);
        assertThat(s.checkedAt()).isEqualTo(T0.plusSeconds(10));
        assertThat(lookup.calls).hasValue(0);
        cache.offer(row(false, 8), T0.plusSeconds(1));                    // 높은 버전: 시각이 이르더라도 채택
        assertThat(ServiceModeCache.evaluate(new ServiceModeCache.Entry(row(false, 8), T0.plusSeconds(1)), T0.plusSeconds(11)).mode())
                .isEqualTo(ServiceMode.OFF);
    }

    /** 커밋 전에 시작해 늦게 끝난 조회(낮은 버전)가 커밋 직후 넣은 새 값을 덮지 못한다 */
    @Test
    void slowReadStartedBeforeCommitDoesNotOverwriteTheCommittedValue() throws Exception {
        CountDownLatch inLookup = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        lookup.result = () -> {
            inLookup.countDown();
            try {
                assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Optional.of(row(false, 3));                            // 커밋 전 값
        };
        CompletableFuture<ServiceModeStatus> slow = CompletableFuture.supplyAsync(cache::current);
        assertThat(inLookup.await(10, TimeUnit.SECONDS)).isTrue();
        clock.advance(Duration.ofMillis(500));
        commit(() -> cache.offerAfterCommit(row(true, 4)));               // 같은 인스턴스의 변경 커밋
        finish.countDown();
        slow.get(10, TimeUnit.SECONDS);
        ServiceModeStatus s = cache.current();
        assertThat(s.mode()).isEqualTo(ServiceMode.ON);
        assertThat(s.row().version()).isEqualTo(4);
        assertThat(s.checkedAt()).isEqualTo(T0.plusMillis(500));
    }

    @Test
    void committedChangeIsVisibleImmediatelyAndRollbackLeavesTheCacheUnchanged() {
        lookup.returns(row(false, 0));
        cache.current();
        rollback(() -> cache.offerAfterCommit(row(true, 1)));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.OFF);
        assertThat(lookup.calls).hasValue(1);
        clock.advance(Duration.ofSeconds(1));
        commit(() -> cache.offerAfterCommit(row(true, 1)));
        ServiceModeStatus s = cache.current();                             // TTL 안이지만 커밋 직후 값
        assertThat(s.mode()).isEqualTo(ServiceMode.ON);
        assertThat(s.checkedAt()).isEqualTo(T0.plusSeconds(1));
        assertThat(lookup.calls).hasValue(1);
    }

    @Test
    void offerAfterCommitOutsideATransactionIsADesignError() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> cache.offerAfterCommit(row(true, 1)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void independentChangeIsSeenAfterTheTtl() {
        lookup.returns(row(false, 0));
        cache.current();
        lookup.returns(row(true, 1));                                      // 다른 인스턴스·비상 명령이 바꿈
        clock.advance(Duration.ofMillis(2_999));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.OFF);
        clock.advance(Duration.ofMillis(1));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.ON);
    }

    @Test
    void onStaysOnAfterTheExpectedEndPasses() {
        lookup.returns(new ServiceModeRow(true, "점검", T0.plusSeconds(5), 1L, T0, 1));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.ON);
        clock.advance(Duration.ofHours(2));
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.ON);      // 자동 OFF 없음
    }

    /** TTL이 지난 뒤 동시에 온 요청은 진행 중인 조회 하나를 함께 기다린다 */
    @Test
    void concurrentRequestsAfterTtlShareOneLookup() throws Exception {
        CountDownLatch inLookup = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        lookup.result = () -> {
            inLookup.countDown();
            try {
                assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Optional.of(row(true, 9));
        };
        List<CompletableFuture<ServiceModeStatus>> all = new ArrayList<>();
        all.add(CompletableFuture.supplyAsync(cache::current));
        assertThat(inLookup.await(10, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 7; i++) {
            all.add(CompletableFuture.supplyAsync(cache::current));
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
        while (System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(all).noneMatch(CompletableFuture::isDone);   // 조회가 끝나기 전에는 아무도 돌아가지 않는다(함께 기다림)
        finish.countDown();
        for (CompletableFuture<ServiceModeStatus> f : all) {
            assertThat(f.get(10, TimeUnit.SECONDS).mode()).isEqualTo(ServiceMode.ON);
        }
        assertThat(lookup.calls).hasValue(1);
    }

    @Test
    void clearForgetsTheLastGoodValue() {
        lookup.returns(row(true, 1));
        cache.current();
        ServiceModeCacheTestAccess.reset(cache);
        lookup.fails();
        assertThat(cache.current().mode()).isEqualTo(ServiceMode.UNKNOWN);
    }

    private static void commit(Runnable work) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            work.run();
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static void rollback(Runnable work) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            work.run();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
