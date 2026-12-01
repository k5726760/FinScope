package com.soloproject.backend.analysis.forecast;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRelay;

/**
 * {@link ForecastProvider} 실제 Python 연동 검증 (P5 5-7e, 선택 실행: {@code FORECAST_PROVIDER_MEASURE=true}일 때만).
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}, 가상 거래·프로필만. 만든 사용자는 끝나면 지운다. 실제 D1 데이터는 쓰지 않는다.</li>
 *   <li>Analytics: 이 테스트가 띄운 uvicorn 자식 프로세스만(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰). 운영 설정
 *       (connect 1초·read 3초·최대 2회 시도·대기 1초). 끝나면 그 프로세스와 자식만 종료한다.</li>
 *   <li>① 경계·무작위 사례: Provider ANALYTICS = 독립 오라클 = 같은 데이터로 5-6 처리기가 저장한 스냅샷, 조회 전후 DB 변화 없음,
 *       HTTP 중 트랜잭션 없음 ② uvicorn 종료 뒤 연결 실패 폴백: SNAPSHOT = 저장 스냅샷, SIMPLE_AVERAGE = 독립 계산
 *       ③ 서킷 OPEN 폴백 ④ 처리 시간·실제 HTTP 시도 수 (조건별 3회).</li>
 * </ul>
 * 결과: {@code build/reports/forecast-provider-measurement.txt}. 운영 p99 측정이 아니다.
 */
class ForecastProviderMeasurement extends ForecastProviderTestSupport {

    private static final Path REPORT = Path.of("build", "reports", "forecast-provider-measurement.txt");
    private static final int REPS = 3;
    private final StringBuilder out = new StringBuilder();
    private final List<Long> users = new ArrayList<>();

    @Test
    @EnabledIfEnvironmentVariable(named = "FORECAST_PROVIDER_MEASURE", matches = "true")
    void measure() throws Exception {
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
                    new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), jsonMapper);   // 운영 값
            line("# ForecastProvider measurement (fake data, soloproject_test, local uvicorn pid=%d)", uvicorn.pid());
            Counting counting = new Counting(real);
            List<long[]> withSnapshot = correctness(counting, real);
            long simpleUser = simpleAverageUser();
            BigInteger[] expectedSimple = expectedSimple(simpleUser);
            throughput(counting);

            stop(uvicorn);                                                  // ② 실제 장애: 연결 실패
            // 실제 연결 실패 경로를 재려고 호출마다 서킷을 닫는다 (리셋 전 상태는 따로 기록: 공유 서킷이 열리는지)
            outage(counting, withSnapshot, simpleUser, expectedSimple, "connection-refused", () -> {
                line("circuitBeforeReset=%s failureRate=%.1f", real.circuitBreaker().getState(),
                        real.circuitBreaker().getMetrics().getFailureRate());
                real.circuitBreaker().reset();
            });
            real.circuitBreaker().transitionToOpenState();                  // ③ 서킷 OPEN
            outage(counting, withSnapshot, simpleUser, expectedSimple, "circuit-open", () -> { });
            line("transactionActiveDuringHttp=%d", counting.txActive.size());
        } finally {
            if (uvicorn.isAlive()) {
                stop(uvicorn);
            }
            for (long u : users) {
                jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
            }
            line("cleanup: usersDeleted=%d remainingUsers=%d", users.size(),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM users", Integer.class));
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
        }
    }

    // ================================================================== ① 정상 결과 비교

    private record Case(String name, String asOf, String coverFrom, String coverTo, java.util.function.Consumer<Long> rows) {
    }

    /** @return 스냅샷이 저장된 사례의 [userId, predicted, longTerm] */
    private List<long[]> correctness(Counting counting, HttpAnalyticsClient real) {
        Random rnd = new Random(57);
        List<Case> cases = new ArrayList<>();
        cases.add(new Case("observed30", "2019-10-15", "2019-09-01", "2019-09-30",
                u -> row(u, "2019-09-10", "Food", 30_000, "VARIABLE", false)));
        cases.add(new Case("zeroSpend", "2019-10-15", "2019-07-01", "2019-09-30", u -> { }));
        cases.add(new Case("eligibility", "2019-10-15", "2019-07-01", "2019-09-30", u -> {
            row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
            row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
            row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);
            row(u, "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
            long refunded = row(u, "2019-08-12", "Food", 7_000, "VARIABLE", false);
            jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' "
                    + "WHERE id = ?", refunded);
            row(u, "2019-06-30", "Food", 1_000, "VARIABLE", false);
        }));
        cases.add(new Case("leapBasis", "2020-03-10", "2019-12-01", "2020-02-29", u -> mix(u, 80, "2019-12-01", 91, rnd)));
        cases.add(new Case("feb89", "2019-05-31", "2019-02-01", "2019-04-30", u -> mix(u, 80, "2019-02-01", 89, rnd)));
        cases.add(new Case("yearBoundary", "2020-01-01", "2019-10-01", "2019-12-31", u -> mix(u, 80, "2019-10-01", 92, rnd)));
        cases.add(new Case("monthEndAsOf", "2019-10-31", "2019-07-01", "2019-09-30", u -> mix(u, 80, "2019-07-01", 92, rnd)));
        for (int i = 0; i < 10; i++) {
            final int n = 50 + rnd.nextInt(400);
            cases.add(new Case("random" + i, "2019-10-" + String.format("%02d", 1 + rnd.nextInt(28)), "2019-07-01",
                    "2019-09-30", u -> mix(u, n, "2019-07-01", 92, rnd)));
        }
        int oracleMismatch = 0;
        int snapshotMismatch = 0;
        int sideEffects = 0;
        List<long[]> saved = new ArrayList<>();
        for (Case c : cases) {
            long u = user("pm-" + UUID.randomUUID() + "@example.com");
            users.add(u);
            profile(u, c.asOf(), 3_000_000, 100_000);
            coverage(u, c.coverFrom(), c.coverTo());
            c.rows().accept(u);
            String before = dump();
            ForecastView v = available(provider(counting).forecast(u));
            sideEffects += dump().equals(before) ? 0 : 1;
            ForecastOracle.Expected e = expectedFrom(jsonMapper.valueToTree(counting.lastRequest));
            boolean same = v.source() == ForecastSource.ANALYTICS && v.predictedMonthlyExpense() == e.predicted()
                    && v.longTermMonthlyExpense() == e.longTerm() && v.fixedMonthlyTotal() == e.fixedTotal()
                    && v.dailyAverage().toPlainString().equals(e.dailyAverage())
                    && v.coverageRatio().toPlainString().equals(e.coverage()) && v.anomalyTotal() == e.anomalyTotal()
                    && v.lowConfidence() == e.lowConfidence() && v.fixedSchedule().size() == e.schedule().size();
            for (int i = 0; same && i < e.schedule().size(); i++) {
                ForecastView.FixedItem a = v.fixedSchedule().get(i);
                ForecastOracle.Item b = e.schedule().get(i);
                same = a.name().equals(b.name()) && a.amount() == b.amount() && a.billingDay() == b.billingDay();
            }
            oracleMismatch += same ? 0 : 1;
            // 같은 데이터로 5-6 FORECAST 처리기(실제 Python)가 저장한 스냅샷
            profileEvent(u);
            new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props,
                    List.of(handler(real, new ForecastConfig.Limits(50_000, 25_000_000))), transactionManager).runOnce();
            Map<String, Object> s = snapshot(u, c.asOf().substring(0, 8) + "01");
            boolean snap = s != null && s.get("predicted_monthly_expense").equals(v.predictedMonthlyExpense())
                    && s.get("long_term_monthly_expense").equals(v.longTermMonthlyExpense())
                    && s.get("fixed_monthly_total").equals(v.fixedMonthlyTotal())
                    && ((BigDecimal) s.get("variable_daily_average")).toPlainString().equals(v.dailyAverage().toPlainString())
                    && ((BigDecimal) s.get("coverage_ratio")).toPlainString().equals(v.coverageRatio().toPlainString())
                    && s.get("anomaly_total").equals(v.anomalyTotal()) && s.get("low_confidence").equals(v.lowConfidence());
            snapshotMismatch += snap ? 0 : 1;
            if (s != null) {
                saved.add(new long[] {u, (Long) s.get("predicted_monthly_expense"), (Long) s.get("long_term_monthly_expense")});
            }
            if (!same || !snap) {
                line("MISMATCH case=%s oracle=%s snapshot=%s", c.name(), same, snap);
            }
        }
        line("correctness cases=%d providerVsOracleMismatch=%d providerVsFiveSixSnapshotMismatch=%d sideEffects=%d",
                cases.size(), oracleMismatch, snapshotMismatch, sideEffects);
        return saved;
    }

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

    // ================================================================== ② ③ 장애 폴백

    private final List<long[]> simpleRows = new ArrayList<>();   // [amount, anomaly 0/1]

    /** 스냅샷 없는 사용자: 07-01~09-10 수집 (72일), 기준 기간 밖·집계 제외 행 포함 */
    private long simpleAverageUser() {
        long u = user("pm-simple-" + UUID.randomUUID() + "@example.com");
        users.add(u);
        profile(u, "2019-10-15", 3_000_000, 0);
        coverage(u, "2019-07-01", "2019-09-10");
        Random rnd = new Random(5);
        String[] types = {"FIXED", "VARIABLE", "UNCLASSIFIED"};
        for (int i = 0; i < 300; i++) {
            String type = types[rnd.nextInt(3)];
            boolean anomaly = "VARIABLE".equals(type) && rnd.nextInt(30) == 0;
            long amount = 1 + rnd.nextInt(300_000);
            row(u, LocalDate.parse("2019-07-01").plusDays(rnd.nextInt(72)).toString(), "S" + i, amount, type, anomaly);
            simpleRows.add(new long[] {amount, anomaly ? 1 : 0});
        }
        long refunded = row(u, "2019-08-12", "Food", 7_000, "VARIABLE", false);
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);
        row(u, "2019-06-30", "Food", 1_000, "VARIABLE", false);
        return u;
    }

    /** 독립 계산 (SQL을 쓰지 않음): [predicted, longTerm, anomalyTotal] */
    private BigInteger[] expectedSimple(long u) {
        BigInteger t = BigInteger.ZERO;
        BigInteger a = BigInteger.ZERO;
        for (long[] r : simpleRows) {
            if (r[1] == 1) {
                a = a.add(BigInteger.valueOf(r[0]));
            } else {
                t = t.add(BigInteger.valueOf(r[0]));
            }
        }
        BigInteger o = BigInteger.valueOf(72);
        return new BigInteger[] {ForecastOracle.ceilDiv(t.multiply(BigInteger.valueOf(31)), o),
                ForecastOracle.ceilDiv(t.multiply(BigInteger.valueOf(304375)), o.multiply(BigInteger.valueOf(10000))), a};
    }

    private void outage(Counting counting, List<long[]> withSnapshot, long simpleUser, BigInteger[] expected,
                        String label, Runnable beforeEachCall) {
        int snapshotMismatch = 0;
        int checked = 0;
        for (long[] s : withSnapshot.subList(0, Math.min(5, withSnapshot.size()))) {
            beforeEachCall.run();
            counting.reset();
            long start = System.nanoTime();
            ForecastView v = available(provider(counting).forecast(s[0]));
            long ms = (System.nanoTime() - start) / 1_000_000;
            checked++;
            boolean ok = v.source() == ForecastSource.SNAPSHOT && v.predictedMonthlyExpense() == s[1]
                    && v.longTermMonthlyExpense() == s[2] && v.versionsMatchCurrent() && v.degraded();
            snapshotMismatch += ok ? 0 : 1;
            line("%s SNAPSHOT user=%d ms=%d providerCalls=%d httpAttempts=%s", label, s[0], ms, counting.calls,
                    counting.attempts);
        }
        for (int rep = 1; rep <= REPS; rep++) {
            beforeEachCall.run();
            counting.reset();
            String before = dump();
            long start = System.nanoTime();
            ForecastView v = available(provider(counting).forecast(simpleUser));
            long ms = (System.nanoTime() - start) / 1_000_000;
            boolean ok = v.source() == ForecastSource.SIMPLE_AVERAGE
                    && BigInteger.valueOf(v.predictedMonthlyExpense()).equals(expected[0])
                    && BigInteger.valueOf(v.longTermMonthlyExpense()).equals(expected[1])
                    && BigInteger.valueOf(v.anomalyTotal()).equals(expected[2]) && v.observedDays() == 72
                    && v.lowConfidence() && v.degraded() && !v.fixedBreakdownAvailable();
            line("%s SIMPLE_AVERAGE rep=%d ms=%d match=%s providerCalls=%d httpAttempts=%s sideEffect=%s", label, rep, ms,
                    ok, counting.calls, counting.attempts, !dump().equals(before));
        }
        line("%s snapshotChecked=%d snapshotMismatch=%d", label, checked, snapshotMismatch);
    }

    // ================================================================== ④ 정상 경로 처리 시간

    private void throughput(Counting counting) {
        Random rnd = new Random(23);
        for (int rows : new int[] {1_000, 10_000}) {
            long u = user("pm-tp-" + UUID.randomUUID() + "@example.com");
            users.add(u);
            profile(u, "2019-10-15", 3_000_000, 0);
            coverage(u, "2019-07-01", "2019-09-30");
            jdbcTemplate.update("""
                    INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                        amount_krw, tx_type, category, expense_type, classification_reason, row_fingerprint)
                    SELECT ?, 'CSV', DATE '2019-07-01' + (g % 92), 'Shop' || (g % 500), 'shop' || (g % 500),
                           1 + (g * 7919) % 200000, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT',
                           md5(g::text || ?) || md5(g::text) FROM generate_series(1, ?) g""", u, rnd.nextLong(), rows);
            for (int rep = 1; rep <= REPS; rep++) {
                counting.reset();
                long start = System.nanoTime();
                ForecastView v = available(provider(counting).forecast(u));
                long ms = (System.nanoTime() - start) / 1_000_000;
                line("normal rows=%d rep=%d source=%s totalMs=%d httpMs=%s providerCalls=%d", rows, rep, v.source(), ms,
                        counting.millis, counting.calls);
            }
        }
    }

    // ================================================================== 관측용 클라이언트

    private static final class Counting implements AnalyticsClient {
        private final AnalyticsClient delegate;
        volatile ForecastRequest lastRequest;
        volatile int calls;
        final List<String> attempts = new CopyOnWriteArrayList<>();
        final List<Long> millis = new CopyOnWriteArrayList<>();
        final List<String> txActive = new CopyOnWriteArrayList<>();

        Counting(AnalyticsClient delegate) {
            this.delegate = delegate;
        }

        void reset() {
            calls = 0;
            attempts.clear();
            millis.clear();
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest r) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ForecastResponse forecast(ForecastRequest r) {
            calls++;
            lastRequest = r;
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                txActive.add(r.requestId());
            }
            long s = System.nanoTime();
            try {
                ForecastResponse res = delegate.forecast(r);
                attempts.add("ok");
                return res;
            } catch (AnalyticsException e) {
                attempts.add(e.kind() + ":" + e.httpAttempts());
                throw e;
            } finally {
                millis.add((System.nanoTime() - s) / 1_000_000);
            }
        }
    }

    // ================================================================== uvicorn (ForecastMeasurement와 같은 방식)

    private static Process startUvicorn(int port, String token) throws Exception {
        File analytics = new File("..", "analytics").getCanonicalFile();
        ProcessBuilder pb = new ProcessBuilder(new File(analytics, ".venv/Scripts/python.exe").getPath(), "-m", "uvicorn",
                "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port), "--log-level", "warning");
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "forecast-provider-measurement-uvicorn.log");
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
