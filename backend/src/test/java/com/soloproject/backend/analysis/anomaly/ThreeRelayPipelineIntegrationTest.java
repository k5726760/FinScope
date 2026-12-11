package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.forecast.ForecastOracle;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.OutboxRelay;

/**
 * P5 완료 기준 "릴레이 3개 파이프라인 순서" (PLAN P5, AGENTS §9.3): 같은 테스트 DB를 쓰는 <b>같은 JVM의 독립 relay 작업자 3개</b>가
 * 실제 CLASSIFY·ANOMALY·FORECAST 처리기로 CSV 적재 이벤트(실제 업로드 API + 실제 ImportWorker)를 동시에 처리한다. Analytics는
 * WireMock 가짜(결정적 동시성 검증용)이며 실제 Python 연계는 {@link PipelineEndToEndMeasurement}가 따로 본다. 독립 프로세스·운영
 * 서버 3개를 띄운 검증이 아니다.
 * <ul>
 *   <li>HTTP 호출 시점마다: 판정 호출이면 그 사용자의 미분류 거래 0건, 예측 호출이면 그 사용자의 대기 CLASSIFY·ANOMALY 0건·미분류 0건,
 *       같은 사용자의 PROCESSING은 1건.</li>
 *   <li>경쟁 근거: 세 relay 모두 이벤트를 처리했고, 서로 다른 relay의 HTTP 호출이 실제로 겹쳤다(동시 진행 최대값 ≥ 2). 호출마다
 *       100ms를 쉬어 겹침이 생기게 한다(트랜잭션 밖).</li>
 *   <li>끝: 이벤트 잔여·DEAD 0, 사용자마다 버전이 한 번씩만 올랐고(중복 반영 없음), 분류·판정·스냅샷·알림이 독립 기대값과 같고,
 *       같은 데이터를 relay 하나로 순서대로 처리한 대조 사용자와 스냅샷이 같다.</li>
 * </ul>
 */
class ThreeRelayPipelineIntegrationTest extends PipelineWireMockSupport {

    private static final int USERS = 6;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final Map<Integer, AtomicInteger> callsByRelay = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> concurrentSameUser = new ConcurrentHashMap<>();
    private final List<String> violations = new CopyOnWriteArrayList<>();

    private long ownerOf(long txId) {
        return jdbcTemplate.queryForObject("SELECT user_id FROM transactions WHERE id = ?", Long.class, txId);
    }

    private int unclassified(long u) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM transactions WHERE user_id = ? AND deleted_at IS NULL AND tx_type = 'EXPENSE'
                   AND entry_kind = 'NORMAL' AND is_excluded = FALSE AND expense_type = 'UNCLASSIFIED'""", Integer.class, u);
    }

    private int processing(long u) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status = 'PROCESSING'",
                Integer.class, u);
    }

    private int openAnalysis(long u) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status IN ('PENDING', 'PROCESSING')
                   AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')""", Integer.class, u);
    }

    /** relay i의 호출을 감싸 순서·동시성 불변 조건을 호출 시점에 확인한다 */
    private AnalyticsClient observed(int relay, AnalyticsClient c) {
        return new AnalyticsClient() {
            private <T> T around(String stage, long user, java.util.function.Supplier<T> call) {
                callsByRelay.computeIfAbsent(relay, k -> new AtomicInteger()).incrementAndGet();
                int now = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(now, Math::max);
                if (concurrentSameUser.computeIfAbsent(user, k -> new AtomicInteger()).incrementAndGet() > 1) {
                    violations.add("two calls for user " + user + " at once");
                }
                try {
                    if (processing(user) > 1) {
                        violations.add("user " + user + " has more than one PROCESSING event");
                    }
                    if ("anomaly".equals(stage) && unclassified(user) > 0) {
                        violations.add("anomaly before classification finished for user " + user);
                    }
                    if ("forecast".equals(stage) && (openAnalysis(user) > 0 || unclassified(user) > 0)) {
                        violations.add("forecast before classify/anomaly finished for user " + user);
                    }
                    Thread.sleep(100);
                    return call.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } finally {
                    concurrentSameUser.get(user).decrementAndGet();
                    inFlight.decrementAndGet();
                }
            }

            @Override
            public ClassificationResponse classify(ClassificationRequest r) {
                return around("classify", ownerOf(r.targets().getFirst().transactionId()), () -> c.classify(r));
            }

            @Override
            public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
                return around("anomaly", ownerOf(r.targets().getFirst().transactionId()), () -> c.detectAnomalies(r));
            }

            @Override
            public ForecastResponse forecast(ForecastRequest r) {
                return around("forecast", ownerOf(r.transactions().getFirst().transactionId()), () -> c.forecast(r));
            }
        };
    }

    private int open() {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE status IN ('PENDING', 'PROCESSING')",
                Integer.class);
    }

    private Map<String, Object> snapshotValues(long u) {
        return jdbcTemplate.queryForMap("""
                SELECT predicted_monthly_expense, long_term_monthly_expense, fixed_monthly_total, variable_daily_average,
                       fixed_schedule::text AS schedule, anomaly_total, observed_days, coverage_ratio, low_confidence
                  FROM monthly_pattern_snapshots WHERE user_id = ? AND target_month = DATE '2019-10-01'""", u);
    }

    private long newUserWithCsv(String tag) {
        String email = "relay3-" + tag + "-" + UUID.randomUUID() + "@example.com";
        String token = signupVerifiedAndLogin(email, PASSWORD);
        putProfile(token, null, 201);
        assertThat(upload(token, UUID.randomUUID().toString(), csvA()).status()).isEqualTo(202);
        return userId(email);
    }

    @Test
    void threeRelaysProcessCsvPipelinesConcurrentlyInStageOrderWithoutDuplicateEffects() throws Exception {
        // 대조군: 같은 데이터를 relay 하나로 순서대로
        long control = newUserWithCsv("control");
        assertThat(worker.drain()).isEqualTo(1);
        drain(relay(analytics()));
        assertSettled(control);
        Map<String, Object> expectedSnapshot = snapshotValues(control);

        List<Long> users = new ArrayList<>();
        for (int i = 0; i < USERS; i++) {
            users.add(newUserWithCsv("u" + i));
            assertThat(worker.drain()).isEqualTo(1);                           // 사용자마다 실제 워커 적재
        }
        runThreeRelays();
        for (long u : users) {
            assertSettled(u);
            long[] v = versions(u);
            assertThat(v).as("user %d: import +1, classify +1, anomaly +1 (no duplicate application)", u)
                    .isEqualTo(versions(control));
            assertThat(eventsOf(u, "ClassificationRequested")).isEqualTo(1);
            assertThat(eventsOf(u, "AnomalyCheckRequested")).isEqualTo(eventsOf(control, "AnomalyCheckRequested"));
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT count(*)::int FROM transactions WHERE user_id = ? AND version > 2""", Integer.class, u))
                    .as("no row changed more than classify + judge").isZero();
            anomalyAlertUnion.clear();
            budgetAlertUnion.clear();
            ForecastOracle.Expected f = verifyUser("relay3-user" + u, u, analytics());
            assertThat(f.predicted()).isEqualTo(((Number) expectedSnapshot.get("predicted_monthly_expense")).longValue());
            assertThat(snapshotValues(u)).as("same snapshot as the sequential control").isEqualTo(expectedSnapshot);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM alerts WHERE user_id = ?", Integer.class, u))
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT count(*)::int FROM alerts WHERE user_id = ?", Integer.class,
                            control));
        }
    }

    /** 독립 relay 3개를 동시에 돌린다 (같은 JVM). 도는 동안 같은 사용자의 PROCESSING이 2건 이상인지 따로 계속 본다 */
    private void runThreeRelays() throws Exception {
        int insertedBefore = jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events", Integer.class);
        List<OutboxRelay> relays = List.of(relay(observed(0, analytics())), relay(observed(1, analytics())),
                relay(observed(2, analytics())));
        CyclicBarrier go = new CyclicBarrier(3);
        AtomicBoolean timeUp = new AtomicBoolean();
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger samples = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Integer>> runs = new ArrayList<>();
        try {
            Future<?> monitor = pool.submit(() -> {
                while (!done.get()) {
                    List<Long> doubled = jdbcTemplate.queryForList("""
                            SELECT user_id FROM outbox_events WHERE status = 'PROCESSING'
                             GROUP BY user_id HAVING count(*) > 1""", Long.class);
                    doubled.forEach(u -> violations.add("monitor: user " + u + " has two PROCESSING events"));
                    samples.incrementAndGet();
                    Thread.sleep(5);
                }
                return null;
            });
            for (OutboxRelay r : relays) {
                runs.add(pool.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    int processed = 0;
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
                    while (open() > 0) {
                        if (System.nanoTime() > deadline) {
                            timeUp.set(true);
                            break;
                        }
                        int n = r.runOnce().processed();
                        processed += n;
                        if (n == 0) {
                            Thread.sleep(20);                                  // 다른 relay가 같은 사용자를 처리 중
                        }
                    }
                    return processed;
                }));
            }
            List<Integer> processed = new ArrayList<>();
            for (Future<Integer> f : runs) {
                processed.add(f.get(180, TimeUnit.SECONDS));
            }
            done.set(true);
            monitor.get(10, TimeUnit.SECONDS);
            assertThat(timeUp).isFalse();
            assertThat(violations).isEmpty();
            assertThat(samples.get()).isPositive();
            assertThat(processed).as("every relay took part").allMatch(n -> n > 0);
            assertThat(callsByRelay.keySet()).containsExactlyInAnyOrder(0, 1, 2);
            assertThat(maxInFlight.get()).as("HTTP calls of different relays overlapped").isGreaterThanOrEqualTo(2);
            int inserted = jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events", Integer.class) - insertedBefore;
            System.out.printf("three relays: processed=%s callsByRelay=%s maxInFlight=%d newEvents=%d monitorSamples=%d%n",
                    processed, callsByRelay, maxInFlight.get(), inserted, samples.get());
        } finally {
            done.set(true);
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    /**
     * 같은 사용자에게 서로 독립인 이벤트가 여러 건(CSV 1 + 수동 등록 3) 동시에 있어도 세 relay가 그 사용자를 동시에 처리하지 않는다.
     * 처리 순서가 대조군과 다를 수 있어 버전 수는 비교하지 않고, 최종 상태를 독립 기대값과 비교한다.
     */
    @Test
    void independentEventsOfTheSameUserAreNeverProcessedConcurrentlyAcrossRelays() throws Exception {
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String email = "relay3-many-" + i + "-" + UUID.randomUUID() + "@example.com";
            String token = signupVerifiedAndLogin(email, PASSWORD);
            putProfile(token, null, 201);
            assertThat(upload(token, UUID.randomUUID().toString(), csvA()).status()).isEqualTo(202);
            assertThat(worker.drain()).isEqualTo(1);
            for (int k = 0; k < 3; k++) {
                assertThat(postManual(token, UUID.randomUUID().toString(), "2019-09-" + (11 + k), "Cash " + k, 21_000 + k,
                        "Restaurants").status()).isEqualTo(201);
            }
            users.add(userId(email));
        }
        runThreeRelays();
        for (long u : users) {
            assertSettled(u);
            anomalyAlertUnion.clear();
            budgetAlertUnion.clear();
            verifyUser("relay3-many-user" + u, u, analytics());
        }
    }
}
