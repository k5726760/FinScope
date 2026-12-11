package com.soloproject.backend.analysis.anomaly;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;

/**
 * P6-7c 실제 FastAPI 성능 측정 (선택 실행: 클래스 단위 {@code P6_REAL_PERF=true}, 없으면 컨텍스트도 만들지 않고 건너뛴다).
 * 정확성 테스트가 아니라 측정 기록이다. 결과: {@code build/reports/p67c-real-perf.txt}, 요청 본문 표본 {@code build/reports/p67c-bodies/}.
 * <ul>
 *   <li>실제 FastAPI: 이 테스트가 띄운 loopback uvicorn(운영 timeout·재시도·서킷, 운영 Hikari 10, 테스트 JVM 힙 기본 512MB).</li>
 *   <li>대조군: 같은 데이터·같은 {@link ForecastProvider} 경로에서 Analytics만 in-JVM WireMock(ForecastOracle로 답함)으로 바꾼 클라이언트.
 *       대조군 응답 계산(Java 오라클)도 같은 JVM CPU를 쓴다.</li>
 *   <li>데이터: P6-6 분포(고정·변동·이상·미분류·소프트 삭제·수동) 거래 1천·1만·5만 사용자, relay 부하 사용자 100명(각 거래 20건),
 *       outbox backlog 125,000행(P6-7a와 같은 규칙), CSV 업로드 1,000·10,000행(파이프라인 단계 비용).</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "P6_REAL_PERF", matches = "true")
@Import(RealAnalyticsSupport.Config.class)
class P6RealAnalyticsMeasurement extends PipelineScenarioSupport {

    private static final Path REPORT = Path.of("build", "reports", "p67c-real-perf.txt");
    private static final Path BODIES = Path.of("build", "reports", "p67c-bodies");
    private static final RealAnalyticsSupport.Uvicorn UVICORN =
            new RealAnalyticsSupport.Uvicorn(Path.of("build", "reports", "p67c-perf-uvicorn.log"));
    private static final PipelineWireMockSupport.OracleForecaster ORACLE = new PipelineWireMockSupport.OracleForecaster();
    private static WireMockServer wiremock;
    private static final List<String> OUT = new CopyOnWriteArrayList<>();
    private static final RealAnalyticsSupport.Recorder REC = RealAnalyticsSupport.RECORDER;
    private static final DateTimeFormatter US = DateTimeFormatter.ofPattern("M/d/yyyy");

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry r) {
        r.add("app.analytics.base-url", UVICORN::baseUrl);
        r.add("app.analytics.internal-token", () -> UVICORN.token);
    }

    @BeforeAll
    static void startServers() {
        rep("uvicorn started pid=%d port=%d (127.0.0.1)", UVICORN.start(), UVICORN.port);
        wiremock = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1").extensions(ORACLE).disableRequestJournal());
        wiremock.start();
        wiremock.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(PipelineWireMockSupport.OracleForecaster.NAME)));
    }

    @AfterAll
    static void stopServers() throws Exception {
        rep("uvicorn stop: %s", UVICORN.stop());
        Thread stopper = new Thread(wiremock::stop, "p67c-wiremock-stop");
        stopper.setDaemon(true);
        stopper.start();
        stopper.join(60_000);
        rep("wiremock stop: %s", stopper.isAlive() ? "HUNG" : "OK");
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, String.join(System.lineSeparator(), OUT) + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    static void rep(String fmt, Object... args) {
        String s = args.length == 0 ? fmt : String.format(fmt, args);
        OUT.add(s);
        System.out.println("[P6-7c perf] " + s);
    }

    @Autowired private AnalyticsClient client;

    @Override
    protected AnalyticsClient analytics() {
        return client;
    }

    // ================================================================== 측정 도구

    private static String pct(List<Long> ms) {
        if (ms.isEmpty()) {
            return "(none)";
        }
        long[] s = ms.stream().mapToLong(Long::longValue).sorted().toArray();
        return String.format("n=%d p50=%d p95=%d%s max=%d ms", s.length, s[idx(s, 0.5)], s[idx(s, 0.95)],
                s.length >= 100 ? " p99=" + s[idx(s, 0.99)] : "", s[s.length - 1]);
    }

    private static int idx(long[] s, double q) {
        return Math.min(s.length - 1, Math.max(0, (int) Math.ceil(q * s.length) - 1));
    }

    private static com.sun.management.OperatingSystemMXBean os() {
        return (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    }

    /** uvicorn과 그 자식(venv 런처가 실제 인터프리터를 자식으로 띄운다)의 누적 CPU ms */
    private static long pythonCpuMs() {
        return ProcessHandle.of(UVICORN.pid()).map(p -> {
            long t = p.info().totalCpuDuration().map(Duration::toMillis).orElse(0L);
            return t + p.descendants().mapToLong(c -> c.info().totalCpuDuration().map(Duration::toMillis).orElse(0L)).sum();
        }).orElse(-1L);
    }

    /** uvicorn 프로세스 트리의 현재 working set (MB, 한 시점 값) */
    private static String pythonMemory() {
        try {
            List<Long> pids = new ArrayList<>();
            pids.add(UVICORN.pid());
            ProcessHandle.of(UVICORN.pid()).ifPresent(p -> p.descendants().forEach(c -> pids.add(c.pid())));
            long kb = 0;
            for (long pid : pids) {
                Process tl = new ProcessBuilder("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH").start();
                String line = new String(tl.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                tl.waitFor(5, TimeUnit.SECONDS);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([\\d,.]+) K\"").matcher(line);
                if (m.find()) {
                    kb += Long.parseLong(m.group(1).replaceAll("[,.]", ""));
                }
            }
            return (kb / 1024) + " MB";
        } catch (Exception e) {
            return "unmeasured(" + e.getClass().getSimpleName() + ")";
        }
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static long gcMs() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime).sum();
    }

    /** 한 구간의 자원: 50ms 표본(시스템 CPU·Hikari) + 구간 차이(JVM CPU·GC·Python CPU) + 잠금 대기 표본 */
    private final class Probe implements AutoCloseable {
        final long jvm0 = os().getProcessCpuTime();
        final long py0 = pythonCpuMs();
        final long gc0 = gcCount();
        final long gcT0 = gcMs();
        final long w0 = System.nanoTime();
        final List<Double> sys = new CopyOnWriteArrayList<>();
        final AtomicInteger hikariMax = new AtomicInteger();
        final AtomicInteger hikariWait = new AtomicInteger();
        final AtomicInteger lockWait = new AtomicInteger();
        final AtomicInteger idleInTx = new AtomicInteger();
        final AtomicBoolean on = new AtomicBoolean(true);
        final Thread t;

        Probe() throws Exception {
            com.zaxxer.hikari.HikariPoolMXBean pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class)
                    .getHikariPoolMXBean();
            t = new Thread(() -> {
                int i = 0;
                while (on.get()) {
                    sys.add(os().getCpuLoad());
                    hikariMax.accumulateAndGet(pool.getActiveConnections(), Math::max);
                    hikariWait.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                    if (i++ % 4 == 0) {
                        try {
                            Map<String, Object> a = jdbcTemplate.queryForMap("""
                                    SELECT count(*) FILTER (WHERE wait_event_type = 'Lock') AS lw,
                                           count(*) FILTER (WHERE state LIKE 'idle in transaction%') AS iit
                                      FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()""");
                            lockWait.accumulateAndGet(((Number) a.get("lw")).intValue(), Math::max);
                            idleInTx.accumulateAndGet(((Number) a.get("iit")).intValue(), Math::max);
                        } catch (RuntimeException ignored) {
                            // 표본 하나 실패는 측정에 영향 없음
                        }
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "p67c-probe");
            t.setDaemon(true);
            t.start();
        }

        String summary(int requests) {
            long wall = System.nanoTime() - w0;
            double[] s = sys.stream().mapToDouble(Double::doubleValue).filter(v -> v >= 0).toArray();
            return String.format("wall=%d ms, %.1f req/s; system CPU avg=%.0f%% max=%.0f%%; JVM CPU=%d ms; Python CPU=%d ms; "
                            + "GC=%d/%d ms; Hikari max active=%d max waiting=%d; pg max lock-wait=%d max idle-in-tx=%d; "
                            + "Python mem(now)=%s", wall / 1_000_000, requests / (wall / 1e9),
                    Arrays.stream(s).average().orElse(Double.NaN) * 100, Arrays.stream(s).max().orElse(Double.NaN) * 100,
                    (os().getProcessCpuTime() - jvm0) / 1_000_000, pythonCpuMs() - py0, gcCount() - gc0, gcMs() - gcT0,
                    hikariMax.get(), hikariWait.get(), lockWait.get(), idleInTx.get(), pythonMemory());
        }

        @Override
        public void close() {
            on.set(false);
            try {
                t.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Timed(int status, long ms, String source) {
        String key() {
            return status + (source == null ? "" : ":" + source);
        }
    }

    private Timed timed(Supplier<Res> call) {
        long s = System.nanoTime();
        Res r = call.get();
        long ms = (System.nanoTime() - s) / 1_000_000;
        String src = null;
        if (r.status() == 200) {
            src = r.json().get("source").asString();
        }
        return new Timed(r.status(), ms, src);
    }

    private List<Long> httpMs(int from, String threadPrefix, String method) {
        return REC.calls.subList(from, REC.calls.size()).stream()
                .filter(c -> c.thread().startsWith(threadPrefix) && c.method().equals(method) && c.outcome().equals("OK"))
                .map(RealAnalyticsSupport.Call::millis).toList();
    }

    // ================================================================== 데이터

    private String seedUser(String email, int n) {
        String token = signupVerifiedAndLogin(email, PASSWORD);
        long u = userId(email);
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 10000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 100000)""", u);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'perf.csv', md5('imp-' || ?) || md5('imp2-' || ?), 'perf.csv', 'COMPLETED',
                    DATE '2019-07-01', DATE '2019-09-30', 1345)""", u, email, email);
        // P6-6 seedUser 분포 (고정비·변동비·이상·미분류·소프트 삭제·수동)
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
                       md5('p7c-' || ? || '-' || g) || md5('q7c-' || ? || '-' || g)
                  FROM (SELECT g, g % 100 AS k, DATE '2019-07-01' + (g % 92) AS d FROM generate_series(1, ?) g) s""",
                u, email, email, n);
        return token;
    }

    private void seedLoadUsersAndBacklog() {
        for (int i = 1; i <= 100; i++) {
            String e = "ld" + i + "@perf.test";
            seedUser(e, 20);
        }
        String ld = "(SELECT array_agg(id ORDER BY id) FROM users WHERE email LIKE 'ld%@perf.test')";
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, published_at) SELECT gen_random_uuid(), 'TRANSACTION', g, (" + ld + ")[1 + g % 100], "
                + "'ClassificationRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'PUBLISHED', now() - interval '1 day' "
                + "FROM generate_series(1, 100000) g");
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role) SELECT 'bk' || g || '@perf.test', 'x', 'ROLE_USER' "
                + "FROM generate_series(1, 200) g");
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

    private void refillRelayEvents() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT u.id, p.version FROM users u JOIN financial_profiles p ON p.user_id = u.id
                 WHERE u.email LIKE 'ld%@perf.test'
                   AND NOT EXISTS (SELECT 1 FROM outbox_events o WHERE o.user_id = u.id
                                    AND o.event_type = 'ForecastRequested' AND o.status IN ('PENDING', 'PROCESSING'))""");
        for (Map<String, Object> r : rows) {
            long u = ((Number) r.get("id")).longValue();
            long v = ((Number) r.get("version")).longValue();
            tx.executeWithoutResult(s -> recorder.record(u, "TRANSACTION", u, OutboxEventType.ForecastRequested,
                    Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
        }
    }

    private static byte[] csv(int rows, int seed) {
        StringBuilder b = new StringBuilder("Date,Description,Amount,Transaction Type,Category,Account Name\n");
        LocalDate start = LocalDate.parse("2019-01-01");
        int days = (int) java.time.temporal.ChronoUnit.DAYS.between(start, AS_OF) + 1;
        java.util.Random r = new java.util.Random(seed);
        int written = 0;
        for (int i = 0; written < rows; i++) {
            LocalDate d = start.plusDays(i % days);
            String line;
            if (d.getDayOfMonth() == 2 && i < days) {
                line = d.format(US) + ",Rent Payment,1000,debit,Mortgage & Rent,Card\n";
            } else if (d.getDayOfMonth() == 20 && i < days) {
                line = d.format(US) + ",City Power,80,debit,Utilities,Card\n";
            } else {
                String cat = r.nextInt(3) == 0 ? "Restaurants" : "Groceries";
                line = d.format(US) + ",Shop " + r.nextInt(60) + "," + (5 + r.nextInt(120)) + ",debit," + cat + ",Card\n";
            }
            b.append(line);
            written++;
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ================================================================== 측정

    @Test
    void measure() throws Exception {
        long t0 = System.nanoTime();
        REC.reset();
        REC.observeDb = false;   // 측정 중에는 호출마다 DB 조회를 하지 않는다 (송신 스레드 txActive는 계속 직접 기록)
        rep("# P6-7c real FastAPI performance (synthetic, soloproject_test, loopback uvicorn port=%d)", UVICORN.port);
        rep("JVM %s max heap %.0f MB, CPUs %d, Hikari max 10, context cache maxSize 8, relay workers: test-driven thread",
                System.getProperty("java.version"), Runtime.getRuntime().maxMemory() / 1048576.0,
                Runtime.getRuntime().availableProcessors());
        Map<Integer, String> tokens = new TreeMap<>();
        Map<Integer, Long> ids = new TreeMap<>();
        for (int n : new int[] {1_000, 10_000, 50_000}) {
            String e = "size" + n + "@perf.test";
            tokens.put(n, seedUser(e, n));
            ids.put(n, userId(e));
        }
        seedLoadUsersAndBacklog();
        for (String t : List.of("users", "transactions", "outbox_events", "financial_profiles", "import_batches")) {
            jdbcTemplate.execute("ANALYZE " + t);
        }
        rep("rows: tx=%,d outbox=%,d users=%,d", jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Long.class),
                jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Long.class),
                jdbcTemplate.queryForObject("SELECT count(*) FROM users", Long.class));

        // ---------------------------------------------------------- A. 거래 수별 공개 예측 단일 요청 (실제 FastAPI)
        rep("\n## A. single GET /forecast per data size (real FastAPI), warm-up 5");
        Files.createDirectories(BODIES);
        for (int n : tokens.keySet()) {
            String token = tokens.get(n);
            for (int i = 0; i < 5; i++) {
                get("/api/v1/me/forecast", "Authorization", bearer(token));
            }
            REC.captureBody = true;
            Res one = get("/api/v1/me/forecast", "Authorization", bearer(token));
            REC.captureBody = false;
            Files.write(BODIES.resolve("forecast-" + n + ".json"), REC.lastBody.get("FORECAST"));
            int reps = n == 50_000 ? 20 : 30;
            int c0 = REC.calls.size();
            List<Long> e2e = new ArrayList<>();
            Map<String, Integer> st = new TreeMap<>();
            String res;
            try (Probe p = new Probe()) {
                for (int i = 0; i < reps; i++) {
                    Timed t = timed(() -> get("/api/v1/me/forecast", "Authorization", bearer(token)));
                    st.merge(t.key(), 1, Integer::sum);
                    if ("ANALYTICS".equals(t.source())) {
                        e2e.add(t.ms());
                    }
                }
                res = p.summary(reps);
            }
            List<RealAnalyticsSupport.Call> cs = REC.calls.subList(c0, REC.calls.size());
            rep("[A %,6d tx] statuses=%s first source=%s requestBytes=%,d | API e2e (200 ANALYTICS only) %s | Java→Python HTTP %s | txActive=%d | %s", n,
                    st, one.json().get("source").asString(), REC.lastBody.get("FORECAST").length, pct(e2e),
                    pct(httpMs(c0, "http-nio", "FORECAST")), cs.stream().filter(RealAnalyticsSupport.Call::txActive).count(), res);
        }

        // ---------------------------------------------------------- B. 같은 데이터·같은 Provider 경로: 실제 FastAPI vs WireMock 오라클
        rep("\n## B. ForecastProvider on the test thread: real FastAPI vs in-JVM WireMock oracle (same data), warm-up 3, n=20");
        HttpAnalyticsClient wm = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + wiremock.port(), "wm-token",
                Duration.ofSeconds(1), Duration.ofSeconds(3),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), jsonMapper);
        for (int n : new int[] {10_000, 50_000}) {
            long u = ids.get(n);
            for (String mode : new String[] {"real", "wiremock"}) {
                ForecastProvider pv = provider(mode.equals("real") ? client : wm);
                for (int i = 0; i < 3; i++) {
                    pv.forecast(u);
                }
                List<Long> ms = new ArrayList<>();
                String res;
                try (Probe p = new Probe()) {
                    for (int i = 0; i < 20; i++) {
                        long s = System.nanoTime();
                        ForecastOutcome o = pv.forecast(u);
                        ms.add((System.nanoTime() - s) / 1_000_000);
                        assertThat(o).isInstanceOf(ForecastOutcome.Available.class);
                    }
                    res = p.summary(20);
                }
                rep("[B %,6d tx %-8s] provider %s | %s", n, mode, pct(ms), res);
            }
        }

        // ---------------------------------------------------------- C. 1만 건 동시성 1·5·10 × relay 끔/켬
        rep("\n## C. 10,000-tx user, concurrency 1/5/10 x relay OFF/ON (relay = production handlers on a dedicated thread)");
        String token10k = tokens.get(10_000);
        OutboxRelay relay = relay(client);
        for (int round = 1; round <= 2; round++) {
            for (boolean relayOn : new boolean[] {false, true}) {
                for (int c : new int[] {1, 5, 10}) {
                    if (relayOn) {
                        refillRelayEvents();
                    }
                    AtomicBoolean running = new AtomicBoolean(relayOn);
                    AtomicInteger relayProcessed = new AtomicInteger();
                    ExecutorService relayThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "p67c-relay"));
                    Future<?> rf = relayThread.submit(() -> {
                        while (running.get()) {
                            relayProcessed.addAndGet(relay.runOnce().processed());
                        }
                    });
                    if (relayOn) {
                        Thread.sleep(300);
                    }
                    int perThread = c == 1 ? 30 : 10;
                    int c0 = REC.calls.size();
                    int relayAtStart = relayProcessed.get();
                    List<Long> ok = new CopyOnWriteArrayList<>();
                    List<Long> other = new CopyOnWriteArrayList<>();
                    Map<String, Integer> st = new java.util.concurrent.ConcurrentSkipListMap<>();
                    String res;
                    ExecutorService ex = Executors.newFixedThreadPool(c);
                    try (Probe p = new Probe()) {
                        CountDownLatch go = new CountDownLatch(1);
                        List<Future<?>> fs = new ArrayList<>();
                        for (int t = 0; t < c; t++) {
                            fs.add(ex.submit(() -> {
                                go.await();
                                for (int i = 0; i < perThread; i++) {
                                    Timed tm = timed(() -> get("/api/v1/me/forecast", "Authorization", bearer(token10k)));
                                    st.merge(tm.key(), 1, Integer::sum);
                                    ("ANALYTICS".equals(tm.source()) ? ok : other).add(tm.ms());
                                }
                                return null;
                            }));
                        }
                        go.countDown();
                        for (Future<?> f : fs) {
                            f.get(10, TimeUnit.MINUTES);
                        }
                        res = p.summary(c * perThread);
                    } finally {
                        ex.shutdownNow();
                    }
                    int relayInWindow = relayProcessed.get() - relayAtStart;
                    running.set(false);
                    rf.get(2, TimeUnit.MINUTES);
                    relayThread.shutdownNow();
                    List<RealAnalyticsSupport.Call> cs = List.copyOf(REC.calls.subList(c0, REC.calls.size()));
                    rep("[C R%d relay=%-3s c=%2d] statuses=%s | 200 ANALYTICS %s | others %s | API HTTP %s | relay events in window=%d, "
                                    + "relay HTTP=%d %s | CB=%s | txActive=%d | %s", round, relayOn ? "ON" : "OFF", c, st,
                            pct(ok), pct(other), pct(httpMs(c0, "http-nio", "FORECAST")), relayInWindow,
                            cs.stream().filter(x -> x.thread().equals("p67c-relay")).count(),
                            pct(httpMs(c0, "p67c-relay", "FORECAST")), cb().getState(),
                            cs.stream().filter(RealAnalyticsSupport.Call::txActive).count(), res);
                }
            }
        }

        // ---------------------------------------------------------- D. 실제 파이프라인 단계별 비용 (CSV 업로드 → CLASSIFY → ANOMALY → FORECAST)
        rep("\n## D. real pipeline stage costs from CSV upload (ImportWorker + relay on the test thread)");
        for (int rows : new int[] {1_000, 10_000}) {
            String e = "csv" + rows + "@perf.test";
            String token = signupVerifiedAndLogin(e, PASSWORD);
            putProfile(token, null, 201);
            drain(relay);   // 프로필 FORECAST (관측 0일 → HTTP 없이 Skipped)
            Res up = upload(token, UUID.randomUUID().toString(), csv(rows, rows));
            assertThat(up.status()).as(up.body()).isEqualTo(202);
            long w0 = System.nanoTime();
            assertThat(worker.drain()).isEqualTo(1);
            long importMs = (System.nanoTime() - w0) / 1_000_000;
            int c0 = REC.calls.size();
            REC.captureBody = rows == 10_000;
            String res;
            long p0 = System.nanoTime();
            int processed;
            try (Probe p = new Probe()) {
                processed = drain(relay);
                res = p.summary(Math.max(1, processed));
            }
            long pipeMs = (System.nanoTime() - p0) / 1_000_000;
            REC.captureBody = false;
            if (rows == 10_000) {
                for (Map.Entry<String, byte[]> b : REC.lastBody.entrySet()) {
                    Files.write(BODIES.resolve(b.getKey().toLowerCase() + "-csv10000.json"), b.getValue());
                }
            }
            List<RealAnalyticsSupport.Call> cs = List.copyOf(REC.calls.subList(c0, REC.calls.size()));
            Map<String, List<Long>> by = new TreeMap<>();
            cs.forEach(c -> by.computeIfAbsent(c.method(), k -> new ArrayList<>()).add(c.millis()));
            long u = userId(e);
            rep("[D csv %,6d rows] import=%d ms, pipeline drain=%d ms (%d events), HTTP calls by stage=%s, settled=%s, "
                            + "stored tx=%d, snapshot=%d, alerts=%d, txActive=%d | %s", rows, importMs, pipeMs, processed,
                    by.entrySet().stream().map(x -> x.getKey() + "×" + x.getValue().size() + " sum=" + x.getValue().stream()
                            .mapToLong(Long::longValue).sum() + "ms " + pct(x.getValue())).toList(),
                    jdbcTemplate.queryForObject("SELECT count(*) = 0 FROM outbox_events WHERE user_id = ? AND status <> 'PUBLISHED'",
                            Boolean.class, u),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM transactions WHERE user_id = ?", Long.class, u),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?", Long.class, u),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM alerts WHERE user_id = ?", Long.class, u),
                    cs.stream().filter(RealAnalyticsSupport.Call::txActive).count(), res);
        }

        rep("\nCB final=%s; total Analytics calls=%d (failures=%d); deadlocks in DB stats=%s", cb().getState(), REC.calls.size(),
                REC.calls.stream().filter(c -> !c.outcome().equals("OK")).count(),
                jdbcTemplate.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class));
        rep("bodies: %s", Files.list(BODIES).map(p -> p.getFileName() + "=" + p.toFile().length()).sorted().toList());
        rep("# total wall %.1f s", (System.nanoTime() - t0) / 1e9);
    }

    private io.github.resilience4j.circuitbreaker.CircuitBreaker cb() {
        return REC.real.circuitBreaker();
    }
}
