package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analysis.classify.ClassificationConfig;
import com.soloproject.backend.analysis.classify.ClassificationStageHandler;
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
import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;
import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

/**
 * ANOMALY 실제 Python 연동 검증·측정 (P5 5-5f, 선택 실행: {@code ANOMALY_MEASURE=true}일 때만). 정확성 테스트가 아니라 측정 기록이다.
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}만, 가짜(가상) 거래만. 측정 사용자는 끝나면 지운다.</li>
 *   <li>Analytics: 이 테스트가 띄운 자식 프로세스 uvicorn(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰)만. 끝나면 그 프로세스와
 *       자식만 종료한다. 실제 D1 데이터는 쓰지 않는다.</li>
 *   <li>① Python {@code minus_months}와 Java 날짜 규칙 비교 ② 실제 Python 분할 동등성(한도 안 단일 vs 분할, 대상별 독립 단일 요청)
 *       ③ 실제 Python으로 점진 계산 = 전체 재계산 ④ 작업량(Σn)별 HTTP 시간 ⑤ 규모·분포별 처리 시간 ⑥ 경계·고부하.</li>
 * </ul>
 * 결과: {@code build/reports/anomaly-measurement.txt}.
 */
class AnomalyMeasurement extends AnomalyTestSupport {

    private static final Path REPORT = Path.of("build", "reports", "anomaly-measurement.txt");
    private static final int REPS = 3;
    private static final String[] CATS = {"Restaurants", "Groceries", "Shopping", "Gas & Fuel", "Fast Food", "Coffee Shops",
            "Alcohol & Bars", "Entertainment", "Home Improvement", "Electronics & Software", "Movies & DVDs", "Music",
            "Clothing", "Books", "Hobbies", "Pharmacy", "Doctor", "Gym", "Hair", "Gifts"};
    private final StringBuilder out = new StringBuilder();

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    @Test
    @EnabledIfEnvironmentVariable(named = "ANOMALY_MEASURE", matches = "true")
    void measure() throws Exception {
        String token = "measure-" + UUID.randomUUID();
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Process uvicorn = startUvicorn(port, token);
        try {
            waitForHealth(port);
            HttpAnalyticsClient real = client(port, token, Duration.ofSeconds(3), 2);
            line("# ANOMALY measurement (fake data, soloproject_test, local uvicorn pid=%d)", uvicorn.pid());
            pythonDateRule();
            equivalence(real);
            incremental(real);
            AnomalyConfig.Limits limits = new AnomalyConfig.Limits(200, 5000, workProbe(port, token));
            boundaries(port, token, real, limits);
            for (String dist : List.of("normal", "skewed")) {
                for (int rows : new int[] {1_000, 10_000, 50_000}) {
                    for (int rep = 1; rep <= REPS; rep++) {
                        throughput(real, dist, rows, rep, limits);
                    }
                }
            }
            for (int rep = 1; rep <= REPS; rep++) {
                heavy(real, rep, limits);
            }
        } finally {
            stop(uvicorn);
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
            System.out.println(out);
        }
    }

    private HttpAnalyticsClient client(int port, String token, Duration read, int attempts) {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + port, token, Duration.ofSeconds(1), read,
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(attempts, Duration.ofSeconds(1))), jsonMapper);
    }

    // ================================================================== ① 날짜 규칙

    private void pythonDateRule() throws Exception {
        File analytics = new File("..", "analytics").getCanonicalFile();
        ProcessBuilder pb = new ProcessBuilder(new File(analytics, ".venv/Scripts/python.exe").getPath(), "-c", """
                from datetime import date, timedelta
                from app.domain.dates import minus_months
                d = date(2000, 1, 1)
                while d < date(2041, 1, 1):
                    print(d.isoformat(), minus_months(d, 12).isoformat())
                    d += timedelta(days=1)
                """);
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        int checked = 0;
        int mismatch = 0;
        int impactChecked = 0;
        Map<LocalDate, LocalDate> py = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String l = r.readLine(); l != null; l = r.readLine()) {
                String[] parts = l.trim().split(" ");
                LocalDate x = LocalDate.parse(parts[0]);
                LocalDate m = LocalDate.parse(parts[1]);
                py.put(x, m);
                checked++;
                if (!AnomalyInputReader.windowStart(x).equals(m)) {
                    mismatch++;
                }
            }
        }
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        // 영향 범위: X ∈ [d + 1, upper(d)] ⇔ Python 기준 분포 [minus_months(X, 12), X − 1]에 d가 있다
        int impactMismatch = 0;
        for (LocalDate d = LocalDate.parse("2015-01-01"); d.isBefore(LocalDate.parse("2030-01-01")); d = d.plusDays(1)) {
            LocalDate end = AnomalyInputReader.impactEnd(d);
            for (LocalDate x = d.minusDays(2); x.isBefore(d.plusDays(380)); x = x.plusDays(1)) {
                boolean inPython = !d.isBefore(py.get(x)) && d.isBefore(x);
                boolean inJava = x.isAfter(d) && !x.isAfter(end);
                impactChecked++;
                if (inPython != inJava) {
                    impactMismatch++;
                }
            }
        }
        line("python-date-rule windowStart checked=%d mismatch=%d impactPairs=%d impactMismatch=%d exit=%d", checked, mismatch,
                impactChecked, impactMismatch, p.exitValue());
    }

    // ================================================================== ② 분할 동등성 (실제 Python)

    private record Selected(List<AnomalyInput.Row> targets, List<AnomalyInput.Row> pool) {
    }

    private Selected select(long u, Map<String, Object> payload) {
        TransactionTemplate ro = new TransactionTemplate(transactionManager);
        ro.setReadOnly(true);
        ro.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return ro.execute(s -> {
            AnomalyInputReader.Selection sel = reader.select(u, reader.parse(jsonMapper.valueToTree(payload)).source());
            return new Selected(sel.targets(), sel.pool());
        });
    }

    private static Map<String, Object> classifiedCsv(long imp) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("trigger", "CLASSIFIED");
        p.put("source_trigger", "CSV_IMPORTED");
        p.put("source_event_id", UUID.randomUUID().toString());
        p.put("transaction_ids", List.of());
        p.put("affected", List.of());
        p.put("import_id", imp);
        p.put("inserted_count", 0);
        p.put("coverage_expanded", true);
        return p;
    }

    private Map<Long, AnomalyDetectionResponse.Result> judgeAll(AnalyticsClient c, List<AnomalyDetectionRequest> reqs) {
        Map<Long, AnomalyDetectionResponse.Result> m = new HashMap<>();
        reqs.forEach(r -> c.detectAnomalies(r).results().forEach(x -> m.put(x.transactionId(), x)));
        return m;
    }

    /** 대상 하나 + 그 대상의 정확한 창만 담은 독립 요청 (기준값) */
    private AnomalyDetectionResponse.Result single(AnalyticsClient c, AnomalyInput.Row t, List<AnomalyInput.Row> pool) {
        LocalDate from = t.transactedOn().minusYears(1);
        List<AnomalyDetectionRequest.BaselineItem> base = pool.stream()
                .filter(p -> p.category().equals(t.category()) && !p.transactedOn().isBefore(from)
                        && p.transactedOn().isBefore(t.transactedOn()) && p.id() != t.id())
                .map(p -> new AnomalyDetectionRequest.BaselineItem(p.id(), p.transactedOn(), p.category(), p.amountKrw()))
                .toList();
        return c.detectAnomalies(new AnomalyDetectionRequest(UUID.randomUUID().toString(), LocalDate.of(2026, 11, 26), 0,
                List.of(new AnomalyDetectionRequest.Target(t.id(), t.version(), t.transactedOn(), t.category(), t.amountKrw())),
                base)).results().getFirst();
    }

    private static boolean same(AnomalyDetectionResponse.Result a, AnomalyDetectionResponse.Result b) {
        return a.isAnomaly() == b.isAnomaly() && java.util.Objects.equals(a.anomalyReason(), b.anomalyReason())
                && java.util.Objects.equals(a.anomalyScore(), b.anomalyScore()) && a.sampleSize() == b.sampleSize()
                && java.util.Objects.equals(a.sampleMean(), b.sampleMean())
                && java.util.Objects.equals(a.sampleStd(), b.sampleStd());
    }

    private void equivalence(AnalyticsClient real) {
        for (String dist : List.of("normal", "skewed")) {
            long u = user("eq-" + UUID.randomUUID() + "@example.com");
            long imp = importBatch(u);
            int rows = generate(u, imp, dist, 1_500, 1_095, 11);
            Selected sel = select(u, classifiedCsv(imp));
            AnomalyBatcher.Batches prod = new AnomalyBatcher(new AnomalyConfig.Limits(200, 5000, 200_000))
                    .split(sel.targets(), sel.pool(), LocalDate.of(2026, 11, 26), 0, () -> UUID.randomUUID().toString());
            Map<Long, AnomalyDetectionResponse.Result> split = judgeAll(real, prod.requests());
            // 한도 안 단일 요청: 앞의 180개 대상 (그 창 합집합이 5,000 이하)
            List<AnomalyInput.Row> head = sel.targets().subList(0, 180);
            AnomalyBatcher.Batches one = new AnomalyBatcher(new AnomalyConfig.Limits(200, 5000, Long.MAX_VALUE))
                    .split(head, sel.pool(), LocalDate.of(2026, 11, 26), 0, () -> UUID.randomUUID().toString());
            Map<Long, AnomalyDetectionResponse.Result> singleRequest = judgeAll(real, one.requests());
            int[] mismatch = new int[4];
            int compared = 0;
            int mw = head.stream().mapToInt(t -> prod.sampleSizes().get(t.id())).max().orElse(1);   // 가장 큰 창
            for (long[] lim : new long[][] {{7, mw + 50, mw * 8L}, {50, mw * 3, mw * 60L}}) {
                AnomalyBatcher.Batches small = new AnomalyBatcher(new AnomalyConfig.Limits((int) lim[0], (int) lim[1], lim[2]))
                        .split(head, sel.pool(), LocalDate.of(2026, 11, 26), 0, () -> UUID.randomUUID().toString());
                Map<Long, AnomalyDetectionResponse.Result> r = judgeAll(real, small.requests());
                for (AnomalyInput.Row t : head) {
                    if (!same(r.get(t.id()), singleRequest.get(t.id()))) {
                        mismatch[0]++;
                    }
                }
                line("equivalence %s head=%d singleRequests=%d splitLimits=%d/%d/%d splitRequests=%d", dist, head.size(),
                        one.requests().size(), lim[0], lim[1], lim[2], small.requests().size());
            }
            // 전체 대상: 운영 분할 결과 vs 대상별 독립 단일 요청, 그리고 Java 오라클(FakeDetector) vs Python
            List<Item> items = sel.pool().stream().map(p -> new Item(p.id(), p.transactedOn(), p.category(), p.amountKrw()))
                    .toList();
            int anomalies = 0;
            for (AnomalyInput.Row t : sel.targets()) {
                AnomalyDetectionResponse.Result s = single(real, t, sel.pool());
                compared++;
                if (!same(split.get(t.id()), s)) {
                    mismatch[1]++;
                }
                if (s.sampleSize() != prod.sampleSizes().get(t.id())) {
                    mismatch[2]++;
                }
                Judgement j = FakeDetector.judge(new Item(t.id(), t.transactedOn(), t.category(), t.amountKrw()), items);
                boolean oracle = j.anomaly() == s.isAnomaly() && java.util.Objects.equals(j.reason(), s.anomalyReason())
                        && java.util.Objects.equals(j.score(), s.anomalyScore() == null ? null : s.anomalyScore().toPlainString())
                        && j.sampleSize() == s.sampleSize();
                if (!oracle) {
                    mismatch[3]++;
                }
                anomalies += s.isAnomaly() ? 1 : 0;
            }
            line("equivalence %s rows=%d targets=%d prodRequests=%d anomalies=%d singleVsSplitMismatch=%d "
                            + "prodVsIndependentMismatch=%d sampleSizeVsJavaMismatch=%d javaOracleVsPythonMismatch=%d compared=%d",
                    dist, rows, sel.targets().size(), prod.requests().size(), anomalies, mismatch[0], mismatch[1], mismatch[2],
                    mismatch[3], compared);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
    }

    // ================================================================== ③ 점진 계산 = 전체 재계산 (실제 Python)

    private void incremental(HttpAnalyticsClient real) throws Exception {
        long u = user("inc-" + UUID.randomUUID() + "@example.com");
        profile(u, "2026-11-25");
        Random rnd = new Random(5);
        List<Long> ids = new ArrayList<>();
        String[] cats = {"Restaurants", "Groceries", "Shopping"};
        for (int i = 0; i < 90; i++) {
            ids.add(transactionService.create(u, UUID.randomUUID().toString(), new CreateTransactionRequest(
                    LocalDate.parse("2025-10-01").plusDays(rnd.nextInt(410)), "inc " + i,
                    (long) (5000 + rnd.nextInt(20000) + (rnd.nextInt(15) == 0 ? 200000 : 0)), "EXPENSE", cats[i % 3], null))
                    .transactionId());
        }
        ClassificationStageHandler cls = new ClassificationStageHandler(classificationReader, classificationWriter, real,
                new ClassificationConfig.Limits(500, 2000), clock);
        AnomalyStageHandler ano = new AnomalyStageHandler(reader, writer, real, new AnomalyConfig.Limits(200, 5000, 200_000),
                clock);
        OutboxRelay relay = relay(cls, ano);
        List<String> steps = new ArrayList<>();
        int totalMismatch = 0;
        for (int step = 0; step < 7; step++) {
            switch (step) {
                case 0 -> steps.add("create90");
                case 1 -> {
                    long id = ids.get(10);
                    transactionService.update(u, id, (Long) tx(id).get("version"),
                            PatchFields.parse(jsonMapper.readTree("{\"amount\":300000}")));
                    steps.add("amount");
                }
                case 2 -> {
                    long id = ids.get(20);
                    transactionService.update(u, id, (Long) tx(id).get("version"),
                            PatchFields.parse(jsonMapper.readTree("{\"transactedOn\":\"2026-03-03\",\"category\":\"Shopping\"}")));
                    steps.add("date+category");
                }
                case 3 -> {
                    transactionService.delete(u, ids.get(30), null);
                    steps.add("delete");
                }
                case 4 -> {
                    long id = ids.get(40);
                    transactionService.confirmExpenseType(u, id, (Long) tx(id).get("version"), "FIXED", false);
                    steps.add("override-fixed");
                }
                case 5 -> {
                    long id = ids.get(40);
                    transactionService.confirmExpenseType(u, id, (Long) tx(id).get("version"), "VARIABLE", false);
                    steps.add("override-variable");
                }
                default -> {
                    StringBuilder csv = new StringBuilder("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n");
                    for (int i = 0; i < 20; i++) {
                        csv.append(LocalDate.parse("2026-06-01").plusDays(i * 7L)).append(",카드A,csv").append(i).append(",")
                                .append(6000 + 731 * i).append(",일반음식점,N\n");
                    }
                    csv.append("2026-09-01,카드A,환불가게,250000,일반음식점,N\n2026-09-03,카드A,환불가게,-250000,일반음식점,Y\n");
                    String file = storage.write(csv.toString().getBytes(StandardCharsets.UTF_8));
                    imports.insertPending(u, "DOMESTIC_CARD", "m.csv", "f".repeat(64), null, file, clock.instant());
                    importWorker.drain();
                    storage.deleteQuietly(file);
                    steps.add("csv+refund");
                }
            }
            drain(relay);
            int dead = count("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status = 'DEAD'", u);
            // 기준값: 현재 원장의 모든 적격 VARIABLE 거래를 실제 Python 독립 단일 요청으로 다시 판정
            Selected all = select(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", jdbcTemplate.queryForList(
                    "SELECT id FROM transactions WHERE user_id = ?", Long.class, u), "affected", List.of()));
            int mismatch = 0;
            for (AnomalyInput.Row t : all.targets()) {
                AnomalyDetectionResponse.Result s = single(real, t, all.pool());
                Judgement st = stored(t.id());
                boolean ok = st.anomaly() == s.isAnomaly() && java.util.Objects.equals(st.reason(), s.anomalyReason())
                        && java.util.Objects.equals(st.score(), s.anomalyScore() == null ? null : s.anomalyScore().toPlainString());
                mismatch += ok ? 0 : 1;
            }
            totalMismatch += mismatch;
            line("incremental step=%s eligible=%d mismatch=%d dead=%d pendingNonForecast=%d", steps.getLast(),
                    all.targets().size(), mismatch, dead, count("""
                            SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND event_type <> 'ForecastRequested'
                               AND status <> 'PUBLISHED'""", u));
        }
        line("incremental totalMismatch=%d anomaliesNow=%d alerts=%d", totalMismatch,
                count("SELECT count(*)::int FROM transactions WHERE user_id = ? AND is_anomaly", u),
                count("SELECT count(*)::int FROM alerts WHERE user_id = ?", u));
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
    }

    // ================================================================== ④ 작업량(Σn)별 HTTP 시간 → max-work 결정

    /** 같은 카테고리 기준 분포 4,800건 + 대상 T건(모두 같은 창) */
    private List<AnomalyDetectionRequest> heavyRequest(int targets, int baseline) {
        List<AnomalyDetectionRequest.BaselineItem> base = new ArrayList<>();
        LocalDate start = LocalDate.parse("2019-01-01");
        for (int i = 0; i < baseline; i++) {
            base.add(new AnomalyDetectionRequest.BaselineItem(1_000_000L + i, start.plusDays(i % 300), "Restaurants",
                    1000 + (i * 7919L) % 50000));
        }
        List<AnomalyDetectionRequest.Target> ts = new ArrayList<>();
        for (int i = 0; i < targets; i++) {
            ts.add(new AnomalyDetectionRequest.Target(2_000_000L + i, 0, LocalDate.parse("2019-11-01"), "Restaurants",
                    1000 + (i * 104729L) % 90000));
        }
        return List.of(new AnomalyDetectionRequest(UUID.randomUUID().toString(), LocalDate.of(2026, 11, 26), 0, ts, base));
    }

    private long workProbe(int port, String token) {
        HttpAnalyticsClient probe = client(port, token, Duration.ofSeconds(60), 1);   // 시간 관찰용 (재시도 없음)
        long chosen = 5000;
        for (int t : new int[] {1, 5, 10, 20, 40, 80, 160, 200}) {
            List<Long> ms = new ArrayList<>();
            for (int rep = 0; rep < REPS; rep++) {
                long s = System.nanoTime();
                probe.detectAnomalies(heavyRequest(t, 4800).getFirst());
                ms.add((System.nanoTime() - s) / 1_000_000);
            }
            ms.sort(Long::compare);
            long work = 4800L * t;
            line("work-probe targets=%d baseline=4800 work=%d httpMs=%s", t, work, ms);
            if (ms.getLast() <= 750) {   // 관측 최대가 목표 1.5초의 절반 이하인 가장 큰 작업량
                chosen = Math.max(chosen, work);
            }
        }
        line("work-probe chosen maxWorkPerRequest=%d (max observed <= 750ms, half of the 1.5s target)", chosen);
        return chosen;
    }

    // ================================================================== ⑥ 경계·고부하

    private void boundaries(int port, String token, HttpAnalyticsClient real, AnomalyConfig.Limits limits) {
        // targets 200 / 201
        for (int count : new int[] {200, 201}) {
            long u = user("b-" + UUID.randomUUID() + "@example.com");
            long imp = importBatch(u);
            jdbcTemplate.update("""
                    INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                        amount_krw, tx_type, category, expense_type, classification_reason, row_fingerprint)
                    SELECT ?, ?, 'CSV', DATE '2019-01-01' + g, 'b', 'b', 1000 + (g * 37) % 900, 'EXPENSE', 'Restaurants',
                           'VARIABLE', 'DEFAULT', md5(?::text || g) || md5(g::text || 'b') FROM generate_series(1, ?) g""",
                    u, imp, u, count);
            Measured m = runEvent(u, classifiedCsv(imp), real, limits);
            line("boundary targets=%d requests=%d status=%s", count, m.input.requests().size(), m.status);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
        // 대상 하나의 기준 분포 5,000 / 5,001
        for (int n : new int[] {5000, 5001}) {
            long u = user("b-" + UUID.randomUUID() + "@example.com");
            jdbcTemplate.update("""
                    INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                        tx_type, category, expense_type, classification_reason, row_fingerprint)
                    SELECT ?, 'CSV', DATE '2018-08-01' + (g % 360), 'b', 'b', 1000 + (g * 37) % 900, 'EXPENSE', 'Restaurants',
                           'VARIABLE', 'DEFAULT', md5(?::text || g) || md5(g::text || 'n') FROM generate_series(1, ?) g""",
                    u, u, n);
            long t = row(u, "2019-07-30", "Restaurants", 50000, "VARIABLE");
            Measured m = runEvent(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(t), "affected", List.of()),
                    real, limits);
            line("boundary baseline=%d n(t)=%d tooLarge=%d requests=%d maxBaseline=%d httpMsMax=%d status=%s reason=%s",
                    n, m.input.sampleSizes().get(t), m.input.tooLarge().size(), m.input.requests().size(),
                    m.input.stats().maxBaselinePerRequest(), m.httpMax(), m.status, tx(t).get("anomaly_reason"));
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
        // 여러 대상의 baseline 합집합 초과: 대상마다 창 약 3,000건, 서로 다른 해
        {
            long u = user("b-" + UUID.randomUUID() + "@example.com");
            List<Long> ts = new ArrayList<>();
            for (int y = 0; y < 3; y++) {
                LocalDate from = LocalDate.parse("2016-01-01").plusYears(2L * y);
                jdbcTemplate.update("""
                        INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                            amount_krw, tx_type, category, expense_type, classification_reason, row_fingerprint)
                        SELECT ?, 'CSV', ?::date + (g % 360), 'b', 'b', 1000 + (g * 37) % 900, 'EXPENSE', 'Restaurants',
                               'VARIABLE', 'DEFAULT', md5(?::text || g || ?) || md5(g::text || 'u') FROM generate_series(1, 3000) g""",
                        u, from, u, y);
                ts.add(row(u, from.plusDays(362).toString(), "Restaurants", 50000, "VARIABLE"));
            }
            Measured m = runEvent(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", ts, "affected", List.of()), real,
                    limits);
            line("boundary unionOver5000 targets=%d n(t)=%s requests=%d maxBaseline=%d status=%s", ts.size(),
                    ts.stream().map(m.input.sampleSizes()::get).toList(), m.input.requests().size(),
                    m.input.stats().maxBaselinePerRequest(), m.status);
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
        }
        // API 계약상 유효한 고부하 요청 (200 대상 × 창 약 4,900, Σn ≈ 98만): 운영 timeout 3초, 재시도 없이 1회만
        HttpAnalyticsClient once = client(port, token, Duration.ofSeconds(3), 1);
        long s = System.nanoTime();
        String outcome;
        try {
            once.detectAnomalies(heavyRequest(200, 4800).getFirst());
            outcome = "OK";
        } catch (AnalyticsException e) {
            outcome = e.getClass().getSimpleName() + ":" + e.kind();
        }
        line("high-load request targets=200 baseline=4800 work=%d readTimeout=3s outcome=%s ms=%d", 200L * 4800, outcome,
                (System.nanoTime() - s) / 1_000_000);
        HttpAnalyticsClient observe = client(port, token, Duration.ofSeconds(120), 1);
        s = System.nanoTime();
        observe.detectAnomalies(heavyRequest(200, 4800).getFirst());
        line("high-load request (observe only, readTimeout=120s) ms=%d", (System.nanoTime() - s) / 1_000_000);
    }

    // ================================================================== ⑤ 규모·분포별

    /**
     * normal: 20개 카테고리에 고르게, 3년. skewed: 2개 카테고리에 90% (대상 대부분 n(t) &gt; 5,000 → BASELINE_TOO_LARGE).
     * 금액은 결정적 의사 난수(hashint8), 1% 확률로 20배 큰 지출.
     */
    private int generate(long u, long imp, String dist, int rows, int days, long seed) {
        String category = "normal".equals(dist) ? "(?::text[])[1 + abs(hashint8(g * 7 + ?)) % 20]"
                : "CASE WHEN abs(hashint8(g * 3 + ?)) % 10 < 9 THEN (?::text[])[1 + abs(hashint8(g * 7 + ?)) % 2] "
                + "ELSE (?::text[])[3 + abs(hashint8(g * 7 + ?)) % 18] END";
        String sql = """
                INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, ?, 'CSV', DATE '2017-01-01' + (abs(hashint8(g * 13 + ?)) % ?)::int, 'm', 'm',
                       (1000 + abs(hashint8(g * 17 + ?)) % 60000) * CASE WHEN abs(hashint8(g * 19 + ?)) % 100 = 0 THEN 20 ELSE 1 END,
                       'EXPENSE', CATEGORY_EXPR, 'VARIABLE', 'DEFAULT', md5(?::text || g) || md5(g::text || ?::text)
                  FROM generate_series(1, ?) g""".replace("CATEGORY_EXPR", category);   // SQL의 %(나머지)를 서식으로 해석하지 않게
        return jdbcTemplate.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql);
            int i = 1;
            ps.setLong(i++, u);
            ps.setLong(i++, imp);
            ps.setLong(i++, seed);
            ps.setInt(i++, days);
            ps.setLong(i++, seed);
            ps.setLong(i++, seed);
            java.sql.Array cats = con.createArrayOf("text", CATS);
            if ("normal".equals(dist)) {
                ps.setArray(i++, cats);
                ps.setLong(i++, seed);
            } else {
                ps.setLong(i++, seed);
                ps.setArray(i++, cats);
                ps.setLong(i++, seed);
                ps.setArray(i++, cats);
                ps.setLong(i++, seed);
            }
            ps.setLong(i++, u);
            ps.setLong(i++, seed);
            ps.setInt(i++, rows);
            return ps;
        });
    }

    private void throughput(HttpAnalyticsClient real, String dist, int rows, int rep, AnomalyConfig.Limits limits) {
        long u = user("tp-" + UUID.randomUUID() + "@example.com");
        long imp = importBatch(u);
        generate(u, imp, dist, rows, 1_095, rows + rep);
        int payloadKeys = count("SELECT count(*)::int FROM (SELECT DISTINCT category, transacted_on FROM transactions "
                + "WHERE import_id = ?) k", imp);
        Measured m = runEvent(u, classifiedCsv(imp), real, limits);
        report(dist + " rows=" + rows + " rep=" + rep, m);
        line("  k11 distinctCategoryDateKeysOfImport=%d estimatedAffectedJsonBytes=%d", payloadKeys,
                (long) payloadKeys * jsonMapper.writeValueAsBytes(Map.of("category", "Electronics & Software",
                        "date", "2019-01-01")).length);
        spotCheck(real, u, m, 30);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
    }

    /** 한 카테고리에 740일 10,000건(대상 n(t) ≈ 4,930), 대상은 마지막 두 달 (계산량이 큰 경우) */
    private void heavy(HttpAnalyticsClient real, int rep, AnomalyConfig.Limits limits) {
        long u = user("hv-" + UUID.randomUUID() + "@example.com");
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, 'CSV', DATE '2018-01-01' + (g % 740), 'h', 'h', 1000 + abs(hashint8(g + ?)) % 60000, 'EXPENSE',
                       'Restaurants', 'VARIABLE', 'DEFAULT', md5(?::text || g) || md5(g::text || 'h') FROM generate_series(1, 10000) g""",
                u, rep, u);
        List<Long> targets = jdbcTemplate.queryForList("SELECT id FROM transactions WHERE user_id = ? AND transacted_on "
                + ">= DATE '2019-11-11'", Long.class, u);
        Measured m = runEvent(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", targets, "affected", List.of()), real,
                limits);
        report("heavy rows=10000 rep=" + rep, m);
        spotCheck(real, u, m, 10);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
    }

    /** 무작위 대상 몇 건: 저장값 = 실제 Python 독립 단일 요청 */
    private void spotCheck(HttpAnalyticsClient real, long u, Measured m, int k) {
        List<AnomalyInput.Row> ts = new ArrayList<>(m.input.targets());
        java.util.Collections.shuffle(ts, new Random(1));
        Map<String, List<AnomalyInput.Row>> pools = new HashMap<>();
        int mismatch = 0;
        int checked = 0;
        for (AnomalyInput.Row t : ts.subList(0, Math.min(k, ts.size()))) {
            if (m.input.tooLarge().contains(t.id())) {
                mismatch += "BASELINE_TOO_LARGE".equals(tx(t.id()).get("anomaly_reason")) ? 0 : 1;
                checked++;
                continue;
            }
            List<AnomalyInput.Row> pool = pools.computeIfAbsent(t.category(), c -> jdbcTemplate.query("""
                    SELECT id, version, transacted_on, category, amount_krw FROM transactions WHERE user_id = ? AND category = ?
                       AND tx_type = 'EXPENSE' AND entry_kind = 'NORMAL' AND is_excluded = FALSE AND expense_type = 'VARIABLE'""",
                    (rs, n) -> new AnomalyInput.Row(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDate.class),
                            rs.getString(4), rs.getLong(5), false, null, null, null), u, c));
            AnomalyDetectionResponse.Result s = single(real, t, pool);
            Judgement st = stored(t.id());
            boolean ok = st.anomaly() == s.isAnomaly() && java.util.Objects.equals(st.reason(), s.anomalyReason())
                    && java.util.Objects.equals(st.score(), s.anomalyScore() == null ? null : s.anomalyScore().toPlainString());
            mismatch += ok ? 0 : 1;
            checked++;
        }
        line("  spot-check vs independent single requests checked=%d mismatch=%d", checked, mismatch);
    }

    // ================================================================== 실행·계측

    private record Measured(AnomalyInput input, String status, List<OutboxRelay.Result> results, long prepareMs,
                            long callMs, long applyMs, long totalMs, List<Long> httpMs, List<Long> bytes, long prepareQueries,
                            long applyQueries, long prepareAllocatedMB, long retainedInputMB) {

        long httpMax() {
            return httpMs.stream().mapToLong(Long::longValue).max().orElse(0);
        }
    }

    private Measured runEvent(long u, Map<String, ?> payload, AnalyticsClient real, AnomalyConfig.Limits limits) {
        long e = event(u, payload);
        CountingJdbc counting = new CountingJdbc(dataSource);
        AnomalyInputReader r = new AnomalyInputReader(counting);
        AnomalyWriter w = new AnomalyWriter(counting, users, new AnomalyAlertWriter(counting, jsonMapper), clock);
        TimingClient timing = new TimingClient(real);
        TimingHandler h = new TimingHandler(new AnomalyStageHandler(r, w, timing, limits, clock), counting);
        Runtime rt = Runtime.getRuntime();
        rt.gc();
        long used0 = rt.totalMemory() - rt.freeMemory();
        long start = System.nanoTime();
        OutboxRelay.TickResult res = new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props,
                List.of(h), transactionManager).runOnce();
        long total = (System.nanoTime() - start) / 1_000_000;
        rt.gc();
        long used1 = rt.totalMemory() - rt.freeMemory();   // h.input을 아직 쥐고 있다: 입력 스냅샷이 차지하는 메모리의 근사
        return new Measured(h.input, status(e), res.results(), h.prepareMs, h.callMs, h.applyMs, total,
                List.copyOf(timing.millis), List.copyOf(timing.bytes), h.prepareQueries, h.applyQueries,
                h.prepareAllocated / (1024 * 1024), Math.max(0, used1 - used0) / (1024 * 1024));
    }

    private void report(String label, Measured m) {
        AnomalyInput.Stats st = m.input.stats();
        List<Long> http = new ArrayList<>(m.httpMs);
        http.sort(Long::compare);
        long p50 = http.isEmpty() ? 0 : http.get(http.size() / 2);
        long maxBytes = m.bytes.stream().mapToLong(Long::longValue).max().orElse(0);
        int maxN = m.input.sampleSizes().values().stream().mapToInt(Integer::intValue).max().orElse(0);
        line("%s status=%s results=%s targets=%d tooLarge=%d judged=%d pool=%d maxN=%d totalWork=%d requests=%d "
                        + "maxTargets=%d maxBaseline=%d maxWork=%d maxRequestBytes=%d prepareQueries=%d applyJdbcQueries=%d "
                        + "prepareMs=%d httpCalls=%d httpMsP50=%d httpMsMax=%d callMs=%d saveMs=%d totalMs=%d "
                        + "prepareAllocMB=%d retainedInputMB=%d timeouts=%d",
                label, m.status, m.results, st.targetCount(), st.tooLargeCount(), st.targetCount() - st.tooLargeCount(),
                st.poolCount(), maxN, st.totalWork(), st.requestCount(), st.maxTargetsPerRequest(),
                st.maxBaselinePerRequest(), st.maxWorkPerRequest(), maxBytes, m.prepareQueries, m.applyQueries, m.prepareMs,
                http.size(), p50, http.isEmpty() ? 0 : http.getLast(), m.callMs, m.applyMs, m.totalMs, m.prepareAllocatedMB,
                m.retainedInputMB, "PUBLISHED".equals(m.status) ? 0 : 1);
    }

    /** 이 측정이 만든 리더·라이터의 JDBC 문장 수를 센다 (JPA 네이티브 쿼리는 세지 않음: users 잠금·버전 4개) */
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

    private final class TimingClient implements AnalyticsClient {
        final AnalyticsClient delegate;
        final List<Long> millis = new CopyOnWriteArrayList<>();
        final List<Long> bytes = new CopyOnWriteArrayList<>();

        TimingClient(AnalyticsClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest request) {
            return delegate.classify(request);
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest request) {
            bytes.add((long) jsonMapper.writeValueAsBytes(request).length);
            long s = System.nanoTime();
            try {
                return delegate.detectAnomalies(request);   // HTTP + 응답 파싱·계약 검증 포함
            } finally {
                millis.add((System.nanoTime() - s) / 1_000_000);
            }
        }

        @Override
        public ForecastResponse forecast(ForecastRequest request) {
            return delegate.forecast(request);
        }
    }

    private static final class TimingHandler implements StageHandler<AnomalyInput, AnomalyResults> {
        final AnomalyStageHandler inner;
        final CountingJdbc counting;
        AnomalyInput input;
        long prepareMs;
        long callMs;
        long applyMs;
        long prepareQueries;
        long applyQueries;
        long prepareAllocated;

        TimingHandler(AnomalyStageHandler inner, CountingJdbc counting) {
            this.inner = inner;
            this.counting = counting;
        }

        @Override
        public OutboxEventType type() {
            return inner.type();
        }

        @Override
        public AnomalyInput prepare(ClaimedEvent event) {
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
        public AnomalyResults call(ClaimedEvent event, AnomalyInput in, Lease lease) {
            long s = System.nanoTime();
            AnomalyResults r = inner.call(event, in, lease);
            callMs = (System.nanoTime() - s) / 1_000_000;
            return r;
        }

        /** users 잠금을 잡은 뒤 결과 저장·알림·다음 이벤트 준비까지 (커밋 직전, 잠금 유지 시간의 근사) */
        @Override
        public StageOutcome apply(ClaimedEvent event, AnomalyInput in, AnomalyResults result) {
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
        File python = new File(analytics, ".venv/Scripts/python.exe");
        ProcessBuilder pb = new ProcessBuilder(python.getPath(), "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1",
                "--port", Integer.toString(port), "--log-level", "warning");
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "anomaly-measurement-uvicorn.log");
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
        out.append(String.format(fmt, args)).append(System.lineSeparator());
        System.out.println(String.format(fmt, args));
    }

}
