package com.soloproject.backend.analysis.forecast;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;

import com.soloproject.backend.analysis.anomaly.AnomalyAlertWriter;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;
import com.soloproject.backend.user.UserRepository;

import tools.jackson.databind.JsonNode;

/**
 * FORECAST 실제 Python 연동 검증·측정 (P5 5-6f, 선택 실행: {@code FORECAST_MEASURE=true}일 때만). 정확성 테스트가 아니라 측정 기록이다.
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}, 가상 거래·프로필만. 측정 사용자는 끝나면 지운다. 실제 D1 데이터는 쓰지 않는다.</li>
 *   <li>Analytics: 이 테스트가 띄운 uvicorn 자식 프로세스만(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰). 끝나면 그 프로세스와
 *       자식만 종료한다.</li>
 *   <li>① 경계·무작위 데이터에서 실제 Python 응답 = 독립 오라클 ② Core 처리기 전체(prepare·call·apply)의 스냅샷 = 오라클
 *       ③ 기준 기간 입력 1천·1만·5만 건(짧은·긴 설명, 일반·편향 분포) 처리 시간 → 단일 요청 한도.</li>
 * </ul>
 * 결과: {@code build/reports/forecast-measurement.txt}.
 */
class ForecastMeasurement extends ForecastTestSupport {

    private static final Path REPORT = Path.of("build", "reports", "forecast-measurement.txt");
    private static final int REPS = 3;
    private final StringBuilder out = new StringBuilder();

    @Autowired private UserRepository users;

    @Test
    @EnabledIfEnvironmentVariable(named = "FORECAST_MEASURE", matches = "true")
    void measure() throws Exception {
        String token = "measure-" + UUID.randomUUID();
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Process uvicorn = startUvicorn(port, token);
        try {
            waitForHealth(port);
            HttpAnalyticsClient real = client(port, token, Duration.ofSeconds(3), 1);   // 운영 timeout, 재시도 없이 1회
            line("# FORECAST measurement (fake data, soloproject_test, local uvicorn pid=%d)", uvicorn.pid());
            correctness(real);
            for (String desc : List.of("short", "long200")) {
                for (String dist : List.of("normal", "skewed")) {
                    boolean stop = false;
                    for (int rows : new int[] {1_000, 10_000, 50_000}) {
                        for (int rep = 1; rep <= REPS && !stop; rep++) {
                            stop = !throughput(real, rows, dist, desc, rep);
                        }
                    }
                }
            }
        } finally {
            stop(uvicorn);
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
        }
    }

    private HttpAnalyticsClient client(int port, String token, Duration read, int attempts) {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + port, token, Duration.ofSeconds(1), read,
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(attempts, Duration.ofSeconds(1))), jsonMapper);
    }

    // ================================================================== ① ② 정확성

    private record Case(String name, String asOf, String coverFrom, String coverTo, java.util.function.Consumer<Long> rows) {
    }

    private void correctness(HttpAnalyticsClient real) {
        Random rnd = new Random(11);
        List<Case> cases = new ArrayList<>();
        cases.add(new Case("observed30", "2019-10-15", "2019-09-01", "2019-09-30", u -> mix(u, 40, "2019-09-01", 30, rnd)));
        cases.add(new Case("coverage83of92", "2019-10-15", "2019-07-10", "2019-09-30", u -> mix(u, 60, "2019-07-10", 83, rnd)));
        cases.add(new Case("coverage82of92", "2019-10-15", "2019-07-11", "2019-09-30", u -> mix(u, 60, "2019-07-11", 82, rnd)));
        cases.add(new Case("unclassified10pct", "2019-10-15", "2019-07-01", "2019-09-30", u -> {
            for (int i = 0; i < 9; i++) {
                row(u, "2019-08-" + String.format("%02d", i + 1), "V" + i, 1000 + i, "VARIABLE", false);
            }
            row(u, "2019-08-20", "U", 500, "UNCLASSIFIED", false);
        }));
        cases.add(new Case("unclassifiedOver10pct", "2019-10-15", "2019-07-01", "2019-09-30", u -> {
            for (int i = 0; i < 17; i++) {
                row(u, "2019-08-" + String.format("%02d", i + 1), "V" + i, 1000 + i, "VARIABLE", false);
            }
            row(u, "2019-08-20", "U", 500, "UNCLASSIFIED", false);
            row(u, "2019-08-21", "U2", 500, "UNCLASSIFIED", false);
        }));
        cases.add(new Case("empty", "2019-10-15", "2019-07-01", "2019-09-30", u -> { }));
        cases.add(new Case("fixedTiesAndNoBillingDay", "2019-10-15", "2019-07-01", "2019-09-30", u -> {
            row(u, "2019-09-05", "Rent", 500_000, "FIXED", false);
            row(u, "2019-09-05", "Rent", 510_000, "FIXED", false);       // 같은 날: id가 큰 것
            long a = row(u, "2019-07-03", "Gym", 30_000, "FIXED", false);
            long b = row(u, "2019-08-17", "Gym", 31_000, "FIXED", false);
            long c = row(u, "2019-09-03", "Gym", 32_000, "FIXED", false);
            jdbcTemplate.update("UPDATE transactions SET billing_day = NULL, classification_reason = 'USER_OVERRIDE', "
                    + "is_user_overridden = TRUE WHERE id IN (?, ?, ?)", a, b, c);   // 최빈 날짜 3일
            row(u, "2019-08-10", "Food", 77_777, "VARIABLE", true);
        }));
        cases.add(new Case("leapBasis", "2020-03-10", "2019-12-01", "2020-02-29", u -> mix(u, 80, "2019-12-01", 91, rnd)));
        cases.add(new Case("yearBoundary", "2020-01-05", "2019-10-01", "2019-12-31", u -> mix(u, 80, "2019-10-01", 92, rnd)));
        cases.add(new Case("monthEndAsOf", "2019-10-31", "2019-07-01", "2019-09-30", u -> mix(u, 80, "2019-07-01", 92, rnd)));
        cases.add(new Case("largeAmounts", "2019-10-15", "2019-07-01", "2019-09-30", u -> {
            for (int i = 0; i < 50; i++) {
                row(u, "2019-08-" + String.format("%02d", 1 + i % 28), "Big" + i, 999_999_999_999L, i % 5 == 0 ? "FIXED" : "VARIABLE",
                        false);
            }
        }));
        for (int i = 0; i < 20; i++) {
            final int n = 50 + rnd.nextInt(400);
            cases.add(new Case("random" + i, "2019-10-" + String.format("%02d", 1 + rnd.nextInt(28)), "2019-07-01",
                    "2019-09-30", u -> mix(u, n, "2019-07-01", 92, rnd)));
        }
        int checked = 0;
        int mismatch = 0;
        int snapshotMismatch = 0;
        for (Case c : cases) {
            long u = user("eq-" + UUID.randomUUID() + "@example.com");
            profile(u, c.asOf(), 3_000_000, 100_000);
            coverage(u, c.coverFrom(), c.coverTo());
            c.rows().accept(u);
            Captured cap = new Captured(real);
            long e = profileEvent(u);
            new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props,
                    List.of(handler(cap, new ForecastConfig.Limits(1_000_000, 100_000_000))), transactionManager).runOnce();
            checked++;
            JsonNode req = jsonMapper.valueToTree(cap.request);
            ForecastOracle.Expected exp = expectedFrom(req);
            ForecastResponse r = cap.response;
            boolean same = r != null && r.predictedMonthlyExpense().longValueExact() == exp.predicted()
                    && r.longTermMonthlyExpense().longValueExact() == exp.longTerm()
                    && r.fixedMonthlyTotal().longValueExact() == exp.fixedTotal()
                    && r.variableDailyAverage().toPlainString().equals(exp.dailyAverage())
                    && r.coverageRatio().toPlainString().equals(exp.coverage())
                    && r.anomalyTotal().longValueExact() == exp.anomalyTotal() && r.lowConfidence() == exp.lowConfidence()
                    && r.fixedSchedule().size() == exp.schedule().size();
            if (same) {
                for (int i = 0; i < exp.schedule().size(); i++) {
                    ForecastResponse.FixedScheduleItem a = r.fixedSchedule().get(i);
                    ForecastOracle.Item b = exp.schedule().get(i);
                    same &= a.name().equals(b.name()) && a.amount().longValueExact() == b.amount()
                            && a.billingDay() == b.billingDay();
                }
            }
            mismatch += same ? 0 : 1;
            Map<String, Object> s = snapshot(u, c.asOf().substring(0, 8) + "01");
            boolean snap = s != null && s.get("predicted_monthly_expense").equals(exp.predicted())
                    && s.get("long_term_monthly_expense").equals(exp.longTerm())
                    && ((BigDecimal) s.get("coverage_ratio")).toPlainString().equals(exp.coverage())
                    && ((BigDecimal) s.get("variable_daily_average")).toPlainString().equals(exp.dailyAverage());
            snapshotMismatch += snap ? 0 : 1;
            if (!same || !snap) {
                line("correctness MISMATCH case=%s status=%s", c.name(), status(e));
            }
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
        line("correctness cases=%d pythonVsOracleMismatch=%d snapshotVsOracleMismatch=%d", checked, mismatch, snapshotMismatch);
    }

    /** 기준 기간 [from, from + days) 안에 n건: 10% FIXED(반복 이름 30개), 10% 미만 UNCLASSIFIED, 나머지 VARIABLE, 1% 이상 지출 */
    private void mix(long u, int n, String from, int days, Random rnd) {
        LocalDate start = LocalDate.parse(from);
        for (int i = 0; i < n; i++) {
            int k = rnd.nextInt(100);
            String type = k < 10 ? "FIXED" : k < 18 ? "UNCLASSIFIED" : "VARIABLE";
            String desc = "FIXED".equals(type) ? "Bill" + rnd.nextInt(30) : "Shop" + rnd.nextInt(500);
            boolean anomaly = "VARIABLE".equals(type) && rnd.nextInt(100) == 0;
            row(u, start.plusDays(rnd.nextInt(days)).toString(), desc, 1 + rnd.nextInt(200_000), type, anomaly);
        }
    }

    private final class Captured implements AnalyticsClient {
        final AnalyticsClient delegate;
        volatile ForecastRequest request;
        volatile ForecastResponse response;
        final List<Long> millis = new CopyOnWriteArrayList<>();
        final List<Long> bytes = new CopyOnWriteArrayList<>();
        volatile String failure;

        Captured(AnalyticsClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest r) {
            return delegate.classify(r);
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
            return delegate.detectAnomalies(r);
        }

        @Override
        public ForecastResponse forecast(ForecastRequest r) {
            request = r;
            bytes.add((long) jsonMapper.writeValueAsBytes(r).length);
            long s = System.nanoTime();
            try {
                response = delegate.forecast(r);   // HTTP + 응답 파싱·계약 검증 포함
                return response;
            } catch (AnalyticsException e) {
                failure = e.getClass().getSimpleName() + ":" + e.kind();
                throw e;
            } finally {
                millis.add((System.nanoTime() - s) / 1_000_000);
            }
        }
    }

    // ================================================================== ③ 처리 시간

    /** @return 다음 규모로 계속해도 되는가 (timeout 등 실패면 false: 반복 부하를 만들지 않는다) */
    private boolean throughput(HttpAnalyticsClient real, int rows, String dist, String desc, int rep) {
        long u = user("tp-" + UUID.randomUUID() + "@example.com");
        profile(u, "2019-10-15", 3_000_000, 100_000);
        coverage(u, "2019-07-01", "2019-09-30");
        String text = "long200".equals(desc) ? "'" + "가".repeat(60) + "' || repeat('x', 120) || g" : "'m' || g";
        String normalized = "skewed".equals(dist) ? "'k' || (g % 5)" : "'n' || (g % 3000)";
        jdbcTemplate.update(("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, anomaly_reason,
                    anomaly_score, row_fingerprint)
                SELECT ?, 'CSV', DATE '2019-07-01' + (g %% 92), left(%s, 200), %s, 1 + abs(hashint8(g + ?)) %% 500000, 'EXPENSE',
                       'Shopping', CASE WHEN g %% 10 = 0 THEN 'FIXED' WHEN g %% 20 = 1 THEN 'UNCLASSIFIED' ELSE 'VARIABLE' END,
                       CASE WHEN g %% 20 = 1 THEN NULL ELSE 'DEFAULT' END,
                       CASE WHEN g %% 10 = 0 THEN 1 + (g %% 28) END,
                       g %% 100 = 3, CASE WHEN g %% 100 = 3 THEN 'Z_SCORE' END, CASE WHEN g %% 100 = 3 THEN 3.100 END,
                       md5(?::text || g) || md5(g::text || 'f') FROM generate_series(1, ?) g""").formatted(text, normalized),
                u, rep, u, rows);
        CountingJdbc counting = new CountingJdbc(dataSource);
        ForecastInputReader r = new ForecastInputReader(counting, new LedgerQueries(counting));
        PendingAnalysis p = new PendingAnalysis(counting);
        ForecastWriter w = new ForecastWriter(counting, users, r, p,
                new AnomalyAlertBackfill(counting, new AnomalyAlertWriter(counting, jsonMapper)),
                new BudgetAlertWriter(counting, jsonMapper), jsonMapper, clock);
        Captured cap = new Captured(real);
        Timing h = new Timing(new ForecastStageHandler(r, w, p, cap, new ForecastConfig.Limits(1_000_000, 200_000_000),
                jsonMapper), counting);
        long e = profileEvent(u);
        Runtime rt = Runtime.getRuntime();
        rt.gc();
        long used0 = rt.totalMemory() - rt.freeMemory();
        long start = System.nanoTime();
        OutboxRelay.TickResult res = new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props,
                List.of(h), transactionManager).runOnce();
        long total = (System.nanoTime() - start) / 1_000_000;
        rt.gc();
        long used1 = rt.totalMemory() - rt.freeMemory();
        String st = status(e);
        line("%s/%s rows=%d rep=%d status=%s result=%s inputTx=%d requestBytes=%s prepareQueries=%d applyJdbcQueries=%d "
                        + "prepareMs=%d httpMs=%s callMs=%d saveMs=%d totalMs=%d prepareAllocMB=%d retainedInputMB=%d failure=%s",
                dist, desc, rows, rep, st, res.results(), h.input == null ? -1 : h.input.stats().transactionCount(),
                cap.bytes, h.prepareQueries, h.applyQueries, h.prepareMs, cap.millis, h.callMs, h.applyMs, total,
                h.prepareAllocated / (1024 * 1024), Math.max(0, used1 - used0) / (1024 * 1024), cap.failure);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        return cap.failure == null && "PUBLISHED".equals(st);
    }

    private static final class CountingJdbc extends JdbcTemplate {
        final AtomicLong statements = new AtomicLong();

        CountingJdbc(DataSource ds) {
            super(ds);
        }

        @Override
        public <T> T query(PreparedStatementCreator psc, PreparedStatementSetter pss, ResultSetExtractor<T> rse) {
            statements.incrementAndGet();
            return super.query(psc, pss, rse);
        }

        @Override
        protected int update(PreparedStatementCreator psc, PreparedStatementSetter pss) {
            statements.incrementAndGet();
            return super.update(psc, pss);
        }
    }

    private static final class Timing implements StageHandler<ForecastInput, ForecastResults> {
        final ForecastStageHandler inner;
        final CountingJdbc counting;
        ForecastInput input;
        long prepareMs;
        long callMs;
        long applyMs;
        long prepareQueries;
        long applyQueries;
        long prepareAllocated;

        Timing(ForecastStageHandler inner, CountingJdbc counting) {
            this.inner = inner;
            this.counting = counting;
        }

        @Override
        public OutboxEventType type() {
            return inner.type();
        }

        @Override
        public ForecastInput prepare(ClaimedEvent event) {
            com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long a0 = mx.getCurrentThreadAllocatedBytes();
            long q0 = counting.statements.get();
            long s = System.nanoTime();
            input = inner.prepare(event);
            prepareMs = (System.nanoTime() - s) / 1_000_000;
            prepareQueries = counting.statements.get() - q0;
            prepareAllocated = mx.getCurrentThreadAllocatedBytes() - a0;
            return input;
        }

        @Override
        public ForecastResults call(ClaimedEvent event, ForecastInput in, Lease lease) {
            long s = System.nanoTime();
            try {
                return inner.call(event, in, lease);
            } finally {
                callMs = (System.nanoTime() - s) / 1_000_000;
            }
        }

        /** users·프로필 잠금을 잡은 뒤 저장까지 (커밋 직전, 잠금 유지 시간의 근사) */
        @Override
        public StageOutcome apply(ClaimedEvent event, ForecastInput in, ForecastResults result) {
            long q0 = counting.statements.get();
            long s = System.nanoTime();
            StageOutcome o = inner.apply(event, in, result);
            applyMs = (System.nanoTime() - s) / 1_000_000;
            applyQueries = counting.statements.get() - q0;
            return o;
        }
    }

    // ================================================================== uvicorn

    private static Process startUvicorn(int port, String token) throws Exception {
        File analytics = new File("..", "analytics").getCanonicalFile();
        ProcessBuilder pb = new ProcessBuilder(new File(analytics, ".venv/Scripts/python.exe").getPath(), "-m", "uvicorn",
                "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port), "--log-level", "warning");
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "forecast-measurement-uvicorn.log");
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
                // 기동 중
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("uvicorn did not start");
    }

    private void stop(Process p) throws InterruptedException {
        List<ProcessHandle> children = p.descendants().toList();
        children.forEach(ProcessHandle::destroy);
        p.destroy();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            children.forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
        }
        line("uvicorn stopped: pid=%d alive=%s descendantsAlive=%d", p.pid(), p.isAlive(),
                children.stream().filter(ProcessHandle::isAlive).count());
    }

    private void line(String fmt, Object... args) {
        String s = String.format(fmt, args);
        out.append(s).append(System.lineSeparator());
        System.out.println(s);
    }

}
