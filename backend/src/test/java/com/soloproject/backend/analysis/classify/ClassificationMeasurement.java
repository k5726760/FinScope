package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

/**
 * CLASSIFY 제한적 실측과 실제 Python 분할 동등성 확인 (P5 5-4 D6). <b>선택 실행</b>: 환경 변수 {@code CLASSIFY_MEASURE=true}일 때만
 * 실행하고, 일반 빌드에서는 '건너뜀' 1건으로 보고된다(측정 전용, 정확성 테스트가 아님).
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}(기존 가드), 가짜 사용자·가맹점·거래만(실제 D1 없음), 최대 5만 행.</li>
 *   <li>Analytics: 이 테스트가 띄운 자식 프로세스 uvicorn(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰)만. 끝나면 그 프로세스와
 *       자식만 종료한다(다른 프로세스는 건드리지 않음).</li>
 *   <li>HTTP 설정은 운영 값 그대로(connect 1초, read 3초, 재시도 1회).</li>
 * </ul>
 * 실행: {@code $env:CLASSIFY_MEASURE='true'; .\gradlew.bat test --tests '*ClassificationMeasurement'}. 결과는
 * {@code build/reports/classify-measurement.txt}.
 */
class ClassificationMeasurement extends ClassifyTestSupport {

    private static final Path REPORT = Path.of("build", "reports", "classify-measurement.txt");
    private final StringBuilder out = new StringBuilder();

    /** 선택 실행: 환경 변수가 없으면 JUnit이 '건너뜀'으로 표시한다(측정 전용이며 정확성 테스트가 아님) */
    @Test
    @EnabledIfEnvironmentVariable(named = "CLASSIFY_MEASURE", matches = "true")
    void measure() throws Exception {
        run();
    }

    // ================================================================== 실행

    private void run() throws Exception {
        String token = "measure-" + UUID.randomUUID();
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Process uvicorn = startUvicorn(port, token);
        try {
            waitForHealth(port);
            HttpAnalyticsClient real = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + port, token,
                    Duration.ofSeconds(1), Duration.ofSeconds(3),
                    new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                    new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), jsonMapper);
            line("# CLASSIFY measurement (fake data, soloproject_test, local uvicorn pid=%d)", uvicorn.pid());
            equivalence(real);
            for (int[] lim : new int[][] {{500, 2000}, {250, 1000}}) {
                for (int rows : new int[] {1_000, 5_000, 20_000, 50_000}) {
                    throughput(real, "normal", rows, lim[0], lim[1]);
                }
                throughput(real, "skewed", 50_000, lim[0], lim[1]);
            }
        } finally {
            stop(uvicorn);
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
            System.out.println(out);
        }
    }

    // ================================================================== 동등성: 같은 스냅샷, 한 번 vs 나눠서

    private void equivalence(AnalyticsClient real) {
        for (String dist : new String[] {"normal", "skewed"}) {
            long u = user("eq-" + dist + "-" + UUID.randomUUID() + "@example.com");
            long imp = importBatch(u);
            generate(u, imp, dist, 1_200, new Random(11));
            ClassificationInputReader.Selection sel = select(u, imp);
            Map<Long, ClassificationResponse.Result> single = classify(real, sel, 100_000, 100_000);
            for (int[] lim : new int[][] {{500, 2000}, {50, 300}, {7, 120}}) {
                Map<Long, ClassificationResponse.Result> split = classify(real, sel, lim[0], lim[1]);
                assertThat(split).as("split %d/%d equals single", lim[0], lim[1]).isEqualTo(single);
            }
            long fixed = single.values().stream().filter(r -> "FIXED".equals(r.expenseType())).count();
            line("equivalence %s: targets=%d pool=%d single-request results == split(500/2000, 50/300, 7/120) results; FIXED=%d",
                    dist, sel.targets().size(), sel.pool().size(), fixed);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
    }

    private ClassificationInputReader.Selection select(long u, long imp) {
        TransactionTemplate ro = new TransactionTemplate(transactionManager);
        ro.setReadOnly(true);
        ro.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return ro.execute(s -> reader.select(u, reader.parse(jsonMapper.valueToTree(csvPayload(imp)))));
    }

    private Map<Long, ClassificationResponse.Result> classify(AnalyticsClient c, ClassificationInputReader.Selection sel,
                                                             int maxT, int maxP) {
        ClassificationBatcher.Batches b = new ClassificationBatcher(new ClassificationConfig.Limits(maxT, maxP))
                .split(sel.targets(), sel.pool(), LocalDate.of(2026, 11, 26), 1, () -> UUID.randomUUID().toString());
        Map<Long, ClassificationResponse.Result> all = new HashMap<>();
        for (ClassificationRequest r : b.requests()) {
            c.classify(r).results().forEach(x -> all.put(x.transactionId(), x));
        }
        return all;
    }

    // ================================================================== 처리량

    private void throughput(HttpAnalyticsClient real, String dist, int rows, int maxT, int maxP) throws Exception {
        long u = user("tp-" + UUID.randomUUID() + "@example.com");
        long imp = importBatch(u);
        generate(u, imp, dist, rows, new Random(rows));
        long eventId = event(u, csvPayload(imp));
        TimingClient timing = new TimingClient(real);
        ClassificationStageHandler inner = new ClassificationStageHandler(reader, writer, timing,
                new ClassificationConfig.Limits(maxT, maxP), clock);
        TimingHandler h = new TimingHandler(inner);
        Runtime rt = Runtime.getRuntime();
        rt.gc();
        long memBefore = rt.totalMemory() - rt.freeMemory();
        long start = System.nanoTime();
        OutboxRelay.TickResult r = new OutboxRelay(repository, recorder,
                new com.soloproject.backend.outbox.OutboxFailurePolicy(props, () -> 0), props, List.of(h),
                transactionManager).runOnce();
        long totalMs = (System.nanoTime() - start) / 1_000_000;
        long memAfter = rt.totalMemory() - rt.freeMemory();
        String status = status(eventId);
        List<Long> http = new ArrayList<>(timing.millis);
        http.sort(Long::compare);
        long maxHttp = http.isEmpty() ? 0 : http.getLast();
        long p50 = http.isEmpty() ? 0 : http.get(http.size() / 2);
        long maxBytes = timing.bytes.stream().mapToLong(Long::longValue).max().orElse(0);
        ClassificationInput.Stats st = h.input == null ? null : h.input.stats();
        line("%s rows=%d limits=%d/%d status=%s result=%s targets=%d pool=%d buckets=%d requests=%d maxPoolPerRequest=%d "
                        + "maxRequestBytes=%d prepareMs=%d httpCalls=%d httpMsP50=%d httpMsMax=%d callMs=%d saveMs=%d "
                        + "totalMs=%d heapDeltaMB=%d unclassifiedLeft=%d",
                dist, rows, maxT, maxP, status, r.results(), st == null ? -1 : st.targetCount(),
                st == null ? -1 : st.poolCount(), st == null ? -1 : st.bucketCount(), st == null ? -1 : st.requestCount(),
                st == null ? -1 : st.maxPoolPerRequest(), maxBytes, h.prepareMs, http.size(), p50, maxHttp, h.callMs,
                h.applyMs, totalMs, (memAfter - memBefore) / (1024 * 1024),
                count("SELECT count(*)::int FROM transactions WHERE user_id = ? AND expense_type = 'UNCLASSIFIED'", u));
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);   // 이 측정이 만든 가짜 데이터만 지운다
    }

    // ================================================================== 가짜 데이터

    private static Map<String, Object> csvPayload(long imp) {
        return Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "inserted_count", 0, "coverage_expanded", true,
                "transaction_ids", List.of(), "affected", List.of());
    }

    /**
     * normal: 가맹점 2,000곳에 고르게, 그중 10%는 매달 같은 날·비슷한 금액(반복 결제 후보).
     * skewed: 가맹점 20곳에 몰림(가맹점·달마다 약 100건 → 창 약 300건), 나머지는 소수 가맹점.
     */
    private void generate(long u, long imp, String dist, int rows, Random rnd) {
        String[] categories = {"Shopping", "Groceries", "Music", "Utilities", "Restaurants", "Internet", "Haircut"};
        List<Object[]> args = new ArrayList<>(rows);
        LocalDate start = LocalDate.of(2018, 1, 1);
        for (int i = 0; i < rows; i++) {
            String desc;
            LocalDate d;
            long amount;
            if ("skewed".equals(dist)) {
                int m = rnd.nextInt(24);
                desc = rnd.nextInt(10) < 9 ? "hot" + rnd.nextInt(20) : "tail" + rnd.nextInt(500);
                d = start.plusMonths(m).withDayOfMonth(1 + rnd.nextInt(28));
                amount = 1000 + rnd.nextInt(50_000);
            } else {
                int merchant = rnd.nextInt(2000);
                desc = "m" + merchant;
                int m = rnd.nextInt(24);
                if (merchant < 200) {   // 반복 결제 후보: 가맹점마다 정해진 날, 금액 ±2%
                    d = start.plusMonths(m).withDayOfMonth(1 + merchant % 28);
                    amount = 10_000 + merchant * 10L + rnd.nextInt(200);
                } else {
                    d = start.plusMonths(m).withDayOfMonth(1 + rnd.nextInt(28));
                    amount = 1000 + rnd.nextInt(50_000);
                }
            }
            args.add(new Object[] {u, imp, Date.valueOf(d), desc, desc, amount, categories[rnd.nextInt(categories.length)],
                    UUID.randomUUID().toString().replace("-", "").repeat(2)});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, expense_type, row_fingerprint)
                VALUES (?, ?, 'CSV', ?, ?, ?, ?, 'EXPENSE', ?, 'UNCLASSIFIED', ?)""", args);
    }

    // ================================================================== uvicorn

    private static Process startUvicorn(int port, String token) throws Exception {
        File analytics = new File("..", "analytics").getCanonicalFile();
        File python = new File(analytics, ".venv/Scripts/python.exe");
        ProcessBuilder pb = new ProcessBuilder(python.getPath(), "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1",
                "--port", Integer.toString(port), "--log-level", "warning");
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "classify-measurement-uvicorn.log");
        Files.createDirectories(log.getParent());
        pb.redirectErrorStream(true).redirectOutput(log.toFile());
        return pb.start();
    }

    private static void waitForHealth(int port) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/internal/v1/health")).timeout(Duration.ofSeconds(1)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) {
                    return;
                }
            } catch (java.io.IOException e) {
                // 아직 기동 중
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("uvicorn did not start");
    }

    /** 이 테스트가 띄운 프로세스와 그 자식만 종료한다 */
    private void stop(Process p) throws InterruptedException {
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
        }
        line("uvicorn stopped: alive=%s descendantsAlive=%d", p.isAlive(), p.descendants().filter(ProcessHandle::isAlive).count());
    }

    private void line(String fmt, Object... args) {
        out.append(String.format(fmt, args)).append(System.lineSeparator());
    }

    // ================================================================== 측정 래퍼

    private final class TimingClient implements AnalyticsClient {
        final AnalyticsClient delegate;
        final List<Long> millis = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Long> bytes = new java.util.concurrent.CopyOnWriteArrayList<>();

        TimingClient(AnalyticsClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest request) {
            bytes.add((long) jsonMapper.writeValueAsBytes(request).length);
            long s = System.nanoTime();
            try {
                return delegate.classify(request);
            } finally {
                millis.add((System.nanoTime() - s) / 1_000_000);
            }
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest request) {
            return delegate.detectAnomalies(request);
        }

        @Override
        public ForecastResponse forecast(ForecastRequest request) {
            return delegate.forecast(request);
        }
    }

    private static final class TimingHandler implements StageHandler<ClassificationInput, ClassificationResults> {
        final ClassificationStageHandler inner;
        ClassificationInput input;
        long prepareMs;
        long callMs;
        long applyMs;

        TimingHandler(ClassificationStageHandler inner) {
            this.inner = inner;
        }

        @Override
        public OutboxEventType type() {
            return inner.type();
        }

        @Override
        public ClassificationInput prepare(ClaimedEvent event) {
            long s = System.nanoTime();
            input = inner.prepare(event);
            prepareMs = (System.nanoTime() - s) / 1_000_000;
            return input;
        }

        @Override
        public ClassificationResults call(ClaimedEvent event, ClassificationInput in, Lease lease) {
            long s = System.nanoTime();
            ClassificationResults r = inner.call(event, in, lease);
            callMs = (System.nanoTime() - s) / 1_000_000;
            return r;
        }

        /** users 잠금을 잡은 뒤 결과 저장까지의 시간 (커밋 직전, 잠금 유지 시간의 근사) */
        @Override
        public StageOutcome apply(ClaimedEvent event, ClassificationInput in, ClassificationResults result) {
            long s = System.nanoTime();
            StageOutcome o = inner.apply(event, in, result);
            applyMs = (System.nanoTime() - s) / 1_000_000;
            return o;
        }
    }
}
