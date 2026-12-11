package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxRelayScheduler;
import com.soloproject.backend.support.HttpApiTest;

/**
 * P6-7a: relay가 다른 사용자 FORECAST 이벤트를 실제로 처리하는 동안의 공개 예측 API 측정 (선택 실행 {@code P6_RELAY_CONC=true},
 * 없으면 SKIP). 정확성 테스트가 아니라 측정 기록이다. 결과: {@code build/reports/p67a-relay-api.txt}.
 * <ul>
 *   <li>데이터(테스트 DB, 합성): 조회 사용자 거래 1만, relay 부하 사용자 300명(각 프로필·수집 기간·거래 20건), outbox backlog
 *       PUBLISHED 100,000·미래 재시도 PENDING 20,000·DEAD 5,000(다른 사용자). 1만 건을 고른 이유: relay가 처리하는 동안 여러 동시성
 *       단계를 반복하기 위해 요청당 비용을 5만 건보다 줄였다(5만 건 수치는 P6-6b 재측정 참고).</li>
 *   <li>relay 활성: 운영 스케줄러·전용 실행기(작업자 1)를 테스트가 20ms마다 polling한다(운영 폴링 5초보다 촘촘하게 부하를 준다).</li>
 *   <li>겹침 증거: 단계 중 relay 작업자 활성 표본 비율, 단계 구간 안에 PUBLISHED된 relay 이벤트 수.</li>
 * </ul>
 */
@TestPropertySource(properties = {"app.outbox.relay.enabled=true", "app.outbox.relay.poll-interval=1h",
        "app.outbox.relay.initial-delay=1h"})
class P6RelayApiConcurrencyMeasurement extends HttpApiTest {

    private static final Path REPORT = Path.of("build", "reports", "p67a-relay-api.txt");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    private static final int LOAD_USERS = 300;

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE).disableRequestJournal());
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + UUID.randomUUID());
    }

    @AfterAll
    static void stopServer() throws Exception {
        Thread stopper = new Thread(SERVER::stop, "p67a-wiremock-stop");
        stopper.setDaemon(true);
        stopper.start();
        stopper.join(60_000);
        Files.writeString(REPORT, (stopper.isAlive() ? "wiremock stop: HUNG" : "wiremock stop: OK") + "\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        if (stopper.isAlive()) {
            throw new AssertionError("WireMock stop did not finish");
        }
    }

    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private OutboxRelayScheduler scheduler;

    @Value("${local.server.port}")
    private int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final StringBuilder out = new StringBuilder();

    private record Res(int status, String code, long nanos) {
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P6_RELAY_CONC", matches = "true")
    void measure() throws Exception {
        long t0 = System.nanoTime();
        try {
            line("# P6-7a relay + public forecast concurrency (synthetic, soloproject_test, WireMock)");
            line("JVM %s, max heap %.0f MB, CPUs %d, Hikari max 10, relay workers 1, maxPerTick 10 (app settings)",
                    System.getProperty("java.version"), Runtime.getRuntime().maxMemory() / 1048576.0,
                    Runtime.getRuntime().availableProcessors());
            waitIdle();
            String token = signupVerifiedAndLogin("view@perf.test", "Passw0rd!demo");
            long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'view@perf.test'", Long.class);
            seedViewer(u);
            seedLoadUsers();
            seedBacklog();
            for (String t : List.of("users", "transactions", "outbox_events", "financial_profiles", "import_batches",
                    "monthly_pattern_snapshots")) {
                jdbcTemplate.execute("ANALYZE " + t);
            }
            line("rows: tx=%,d outbox=%,d users=%,d", count("transactions"), count("outbox_events"), count("users"));
            SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                    .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
            FAKE.reset();
            analyticsClient.circuitBreaker().reset();
            for (int i = 0; i < 30; i++) {   // 준비 (기록 안 함)
                call(token);
            }
            for (int round = 1; round <= 2; round++) {
                line("\n================ ROUND %d ================", round);
                for (boolean relayOn : new boolean[] {false, true}) {
                    for (int c : new int[] {1, 5, 10}) {
                        phase(String.format("R%d relay=%s c=%d", round, relayOn ? "ON " : "OFF", c), token, relayOn, c,
                                c == 1 ? 50 : 10);
                    }
                }
            }
            // 같은 사용자 분석 대기: 503 경로 (relay 활성)
            jdbcTemplate.update("""
                    INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                        next_retry_at) VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested',
                        '{"trigger":"MANUAL_CREATED","transaction_ids":[1]}', 'PENDING', now() + interval '1 hour')""", u);
            line("\n================ own analysis pending (expect 503) ================");
            phase("PENDING relay=ON  c=10", token, true, 10, 10);
            line("\nCB final state=%s, failed calls in window=%d", analyticsClient.circuitBreaker().getState(),
                    analyticsClient.circuitBreaker().getMetrics().getNumberOfFailedCalls());
            line("outbox PROCESSING left=%d, relay events left PENDING(now)=%d", count("outbox_events WHERE status = "
                    + "'PROCESSING'"), count("outbox_events WHERE event_type = 'ForecastRequested' AND status = 'PENDING'"));
            line("\n# total wall %.1f s", (System.nanoTime() - t0) / 1e9);
        } catch (Exception | AssertionError e) {
            line("MEASUREMENT FAILED: %s", e);
            throw e;
        } finally {
            waitIdle();
            try {
                GuardedDatabaseReset.truncateAllExceptFlywayHistory(dataSource);   // 2026-12-08 검사한 연결로 실행
                line("cleanup: TRUNCATE done (test DB)");
            } catch (RuntimeException | java.sql.SQLException e) {
                line("cleanup failed: %s", e.getClass().getName());
            }
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ 한 단계

    private void phase(String label, String token, boolean relayOn, int threads, int perThread) throws Exception {
        if (relayOn) {
            refillRelayEvents();
        }
        waitIdle();
        int http0 = FAKE.calls.get();
        CircuitStateCounter cb = new CircuitStateCounter();
        Map<String, Object> db0 = dbStats();
        long gcN0 = gcCount();
        long gcT0 = gcTime();
        long cpu0 = os().getProcessCpuTime();
        Timestamp from = jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger relaySamples = new AtomicInteger();
        AtomicInteger relayActive = new AtomicInteger();
        AtomicInteger hikariMaxActive = new AtomicInteger();
        AtomicInteger hikariMaxWaiting = new AtomicInteger();
        AtomicInteger lockWaitMax = new AtomicInteger();
        AtomicInteger openTxMax = new AtomicInteger();
        List<Double> sysCpu = java.util.Collections.synchronizedList(new ArrayList<>());
        com.zaxxer.hikari.HikariPoolMXBean pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class)
                .getHikariPoolMXBean();
        Thread driver = new Thread(() -> {
            int i = 0;
            while (running.get()) {
                if (relayOn) {
                    scheduler.submitIdleWorkers();
                }
                relaySamples.incrementAndGet();
                if (scheduler.activeWorkers() > 0) {
                    relayActive.incrementAndGet();
                }
                hikariMaxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                hikariMaxWaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                sysCpu.add(os().getCpuLoad());
                if (i++ % 5 == 0) {
                    try {
                        Map<String, Object> a = jdbcTemplate.queryForMap("""
                                SELECT count(*) FILTER (WHERE wait_event_type = 'Lock') AS lock_wait,
                                       count(*) FILTER (WHERE xact_start IS NOT NULL) AS open_tx
                                  FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()""");
                        lockWaitMax.accumulateAndGet(((Number) a.get("lock_wait")).intValue(), Math::max);
                        openTxMax.accumulateAndGet(((Number) a.get("open_tx")).intValue(), Math::max);
                    } catch (RuntimeException ignored) {
                        // 표본 하나 실패는 측정에 영향 없음
                    }
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "p67a-relay-driver");
        driver.setDaemon(true);
        driver.start();
        Thread.sleep(relayOn ? 300 : 0);   // relay가 먼저 일을 시작하도록
        long w0 = System.nanoTime();
        List<Res> all = new ArrayList<>();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<List<Res>>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(ex.submit(() -> {
                    go.await();
                    List<Res> rs = new ArrayList<>();
                    for (int i = 0; i < perThread; i++) {
                        rs.add(call(token));
                    }
                    return rs;
                }));
            }
            go.countDown();
            for (Future<List<Res>> f : fs) {
                all.addAll(f.get(10, TimeUnit.MINUTES));
            }
        } finally {
            ex.shutdownNow();
        }
        long wall = System.nanoTime() - w0;
        Timestamp to = jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        running.set(false);
        driver.join(5_000);
        long cpu = os().getProcessCpuTime() - cpu0;
        long gcN = gcCount() - gcN0;
        long gcT = gcTime() - gcT0;
        waitIdle();
        int relayPublishedInWindow = jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE event_type "
                + "= 'ForecastRequested' AND published_at BETWEEN ? AND ?", Integer.class, from, to);
        Thread.sleep(1_500);   // 통계 반영
        Map<String, Object> db1 = dbStats();
        int apiHttp = (int) all.stream().filter(r -> r.status() == 200).count();
        Map<String, Integer> byStatus = new TreeMap<>();
        all.forEach(r -> byStatus.merge(r.status() + (r.code() == null ? "" : " " + r.code()), 1, Integer::sum));
        line("[PHASE] %-24s n=%d statuses=%s wall=%.0f ms", label, all.size(), byStatus, wall / 1e6);
        line("    200: %s", pct(all.stream().filter(r -> r.status() == 200).mapToLong(Res::nanos).toArray()));
        long[] other = all.stream().filter(r -> r.status() != 200).mapToLong(Res::nanos).toArray();
        if (other.length > 0) {
            line("    non-200: %s", pct(other));
        }
        line("    relay: published in window=%d, worker active in %.0f%% of %d samples; Analytics HTTP total=%d "
                + "(API 200s=%d, relay≈%d)", relayPublishedInWindow, 100.0 * relayActive.get() / Math.max(1, relaySamples.get()),
                relaySamples.get(), FAKE.calls.get() - http0, apiHttp, FAKE.calls.get() - http0 - apiHttp);
        line("    Hikari max active=%d max waiting=%d | pg sessions: max lock-wait=%d max open-tx=%d | deadlocks Δ=%s",
                hikariMaxActive.get(), hikariMaxWaiting.get(), lockWaitMax.get(), openTxMax.get(),
                ((Number) db1.get("deadlocks")).longValue() - ((Number) db0.get("deadlocks")).longValue());
        double[] cpuS = sysCpu.stream().mapToDouble(Double::doubleValue).filter(v -> v >= 0).toArray();
        line("    CPU: system avg=%.0f%% max=%.0f%%, test JVM CPU=%.0f ms; GC=%d collections %d ms; CB=%s transitions=%s",
                Arrays.stream(cpuS).average().orElse(Double.NaN) * 100, Arrays.stream(cpuS).max().orElse(Double.NaN) * 100,
                cpu / 1e6, gcN, gcT, analyticsClient.circuitBreaker().getState(), cb.close());
    }

    /** 단계 동안 서킷 상태 전환 기록 */
    private final class CircuitStateCounter {
        private final List<String> transitions = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final io.github.resilience4j.core.EventConsumer<io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnStateTransitionEvent> c =
                e -> transitions.add(e.getStateTransition().toString());

        CircuitStateCounter() {
            analyticsClient.circuitBreaker().getEventPublisher().onStateTransition(c);
        }

        List<String> close() {
            return List.copyOf(transitions);
        }
    }

    // ------------------------------------------------------------------ 데이터

    private void seedViewer(long u) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 10000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 100000)""", u);
        coverage(u);
        rows(u, 10_000, "V");
    }

    private void coverage(long u) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'perf.csv', md5('imp-' || ?) || md5('imp2-' || ?), 'perf.csv', 'COMPLETED',
                    DATE '2019-07-01', DATE '2019-09-30', 1345)""", u, u, u);
    }

    /** P6-6 seedUser와 같은 분포(고정비·변동비·이상·미분류·소프트 삭제) */
    private void rows(long u, int n, String tag) {
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_excluded, exclusion_reason,
                    deleted_at, is_anomaly, anomaly_reason, anomaly_score, row_fingerprint)
                SELECT ?, CASE WHEN k BETWEEN 10 AND 13 THEN 'MANUAL' ELSE 'CSV' END, d,
                       'Merchant ' || (g % 200), 'merchant ' || (g % 200),
                       CASE WHEN k < 3 THEN 3000000 WHEN k BETWEEN 3 AND 7 THEN 50000 + (g % 7) * 1000
                            WHEN k = 9 THEN 900000 ELSE 5000 + (g * 37) % 50000 END,
                       CASE WHEN k < 3 THEN 'INCOME' ELSE 'EXPENSE' END,
                       CASE WHEN k < 3 THEN 'Income' WHEN k BETWEEN 3 AND 7 THEN 'Bills' ELSE 'Restaurants' END,
                       CASE WHEN k < 3 THEN NULL WHEN k BETWEEN 3 AND 7 THEN 'FIXED' WHEN k = 8 THEN 'UNCLASSIFIED'
                            ELSE 'VARIABLE' END,
                       CASE WHEN k < 3 OR k = 8 THEN NULL WHEN k BETWEEN 3 AND 7 THEN 'RECURRING_PATTERN' ELSE 'DEFAULT' END,
                       CASE WHEN k BETWEEN 3 AND 7 THEN EXTRACT(DAY FROM d)::smallint END,
                       k IN (10, 11), CASE WHEN k IN (10, 11) THEN 'MANUAL_DELETED' END,
                       CASE WHEN k IN (10, 11) THEN now() END,
                       k = 9, CASE WHEN k = 9 THEN 'Z_SCORE' END, CASE WHEN k = 9 THEN 3.100 END,
                       md5('p7-' || ? || '-' || g) || md5('q7-' || ? || '-' || g)
                  FROM (SELECT g, g % 100 AS k, DATE '2019-07-01' + (g % 92) AS d FROM generate_series(1, ?) g) s""",
                u, tag, tag, n);
    }

    private void seedLoadUsers() {
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role)
                SELECT 'ld' || g || '@perf.test', 'x', 'ROLE_USER' FROM generate_series(1, ?) g""", LOAD_USERS);
        List<Long> ids = jdbcTemplate.queryForList("SELECT id FROM users WHERE email LIKE 'ld%@perf.test' ORDER BY id",
                Long.class);
        for (long id : ids) {
            jdbcTemplate.update("""
                    INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                        target_savings) VALUES (?, 1000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 0)""", id);
            coverage(id);
            rows(id, 20, "L" + id);
        }
    }

    /** 다른 사용자(load 사용자에게 분배) backlog: PUBLISHED 100,000, 미래 재시도 PENDING 20,000(분석), DEAD 5,000 */
    private void seedBacklog() {
        String ld = "(SELECT array_agg(id ORDER BY id) FROM users WHERE email LIKE 'ld%@perf.test')";
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, published_at) SELECT gen_random_uuid(), 'TRANSACTION', g, (" + ld + ")[1 + g % " + LOAD_USERS
                + "], 'ClassificationRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'PUBLISHED', now() - interval '1 day' "
                + "FROM generate_series(1, 100000) g");
        // 미래 재시도 PENDING은 load 사용자가 아닌 별도 사용자(load 사용자의 FORECAST 처리와 분석 대기 규칙을 섞지 않기 위해)
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role)
                SELECT 'bk' || g || '@perf.test', 'x', 'ROLE_USER' FROM generate_series(1, 200) g""");
        String bk = "(SELECT array_agg(id ORDER BY id) FROM users WHERE email LIKE 'bk%@perf.test')";
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, next_retry_at) SELECT gen_random_uuid(), 'TRANSACTION', g, (" + bk + ")[1 + g % 200], "
                + "'ClassificationRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'PENDING', now() + interval '1 hour' "
                + "FROM generate_series(1, 20000) g");
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, retry_count, last_error, dead_at) SELECT gen_random_uuid(), 'TRANSACTION', g, (" + bk
                + ")[1 + g % 200], 'ForecastRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'DEAD', 5, 'SERVER_ERROR:500', "
                + "now() FROM generate_series(1, 5000) g");
    }

    /** relay 부하: load 사용자마다 지금 처리할 FORECAST 이벤트 1건을 채운다(남은 PENDING이 없을 때만) */
    private void refillRelayEvents() {
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload)
                SELECT gen_random_uuid(), 'TRANSACTION', u.id, u.id, 'ForecastRequested',
                       jsonb_build_object('trigger', 'PROFILE_UPDATED', 'profile_version', p.version)
                  FROM users u JOIN financial_profiles p ON p.user_id = u.id
                 WHERE u.email LIKE 'ld%@perf.test'
                   AND NOT EXISTS (SELECT 1 FROM outbox_events o WHERE o.user_id = u.id
                                    AND o.event_type = 'ForecastRequested' AND o.status = 'PENDING')""");
    }

    // ------------------------------------------------------------------ 측정 도구

    private Res call(String token) {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me/forecast"))
                .timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token).GET().build();
        long s = System.nanoTime();
        try {
            HttpResponse<String> res = http.send(r, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long ns = System.nanoTime() - s;
            FAKE.requests.clear();
            String code = null;
            if (res.statusCode() != 200) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"code\":\"([A-Z_]+)\"").matcher(res.body());
                code = m.find() ? m.group(1) : "?";
            }
            return new Res(res.statusCode(), code, ns);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void waitIdle() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (scheduler.activeWorkers() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    private static com.sun.management.OperatingSystemMXBean os() {
        return (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static long gcTime() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime).sum();
    }

    private Map<String, Object> dbStats() {
        return jdbcTemplate.queryForMap("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()");
    }

    private long count(String tableAndWhere) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + tableAndWhere, Long.class);
    }

    private static String pct(long[] ns) {
        if (ns.length == 0) {
            return "(none)";
        }
        long[] s = ns.clone();
        Arrays.sort(s);
        return String.format("n=%d min=%.1f p50=%.1f p95=%.1f max=%.1f ms", s.length, s[0] / 1e6, s[idx(s, 0.5)] / 1e6,
                s[idx(s, 0.95)] / 1e6, s[s.length - 1] / 1e6);
    }

    private static int idx(long[] s, double q) {
        return Math.min(s.length - 1, (int) Math.ceil(q * s.length) - 1);
    }

    private void line(String fmt, Object... args) {
        String s = args.length == 0 ? fmt : String.format(fmt, args);
        out.append(s).append('\n');
        System.out.println("[P6-7a] " + s);
    }
}
