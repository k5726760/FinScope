package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * P6-6b: Flyway V6 인덱스({@code idx_outbox_user_pending})가 적용된 실제 스키마에서 대표 SQL·API를 다시 잰다
 * (선택 실행 {@code P6_V6_MEASURE=true}, 없으면 SKIP). 정확성 테스트가 아니라 측정 기록이다. 테스트 DB에 인덱스를 만들거나 지우지
 * 않는다(V6는 Flyway 관리 인덱스). 데이터·방법은 P6-6a({@code P6IndexComparisonMeasurement})와 같은 규칙을 복사해 쓰고 후보 변형은 없다.
 * 결과: {@code build/reports/p6b-v6-index.txt}·{@code p6b-v6-explain.txt}.
 */
@Import(P6SqlRecorder.Config.class)
class P6V6IndexMeasurement extends HttpApiTest {

    private static final Path REPORT = Path.of("build", "reports", "p6b-v6-index.txt");
    private static final Path EXPLAIN = Path.of("build", "reports", "p6b-v6-explain.txt");
    /** P6-6b 후속 동시 요청 재측정 결과 (기존 p6b-v6-index.txt를 덮어쓰지 않는다) */
    private static final Path CONC_REPORT = Path.of("build", "reports", "p6b2-concurrency.txt");
    private static volatile Path stopReport = REPORT;
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireTiming TIMING = new WireTiming();
    private static final WireMockServer SERVER = startServer();
    private static final String PASSWORD = "Passw0rd!demo";
    private static final int BACKLOG_USERS = 200;
    private static final long STOP_WATCHDOG_SECONDS = 60;

    static final String PENDING_SQL = """
            SELECT EXISTS (SELECT 1 FROM outbox_events
                            WHERE user_id = ? AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                              AND status IN ('PENDING', 'PROCESSING'))""";   // PendingAnalysis와 같은 문장

    private static final String V6_INDEX = "idx_outbox_user_pending";

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE, TIMING).disableRequestJournal());
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + java.util.UUID.randomUUID());
    }

    @AfterAll
    static void stopServer() throws Exception {
        Thread stopper = new Thread(SERVER::stop, "p6b-wiremock-stop");
        stopper.setDaemon(true);
        long s = System.nanoTime();
        stopper.start();
        stopper.join(TimeUnit.SECONDS.toMillis(STOP_WATCHDOG_SECONDS));
        String r = stopper.isAlive() ? "wiremock stop: HUNG" : String.format("wiremock stop: OK in %.0f ms",
                (System.nanoTime() - s) / 1e6);
        Files.writeString(stopReport, r + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        if (stopper.isAlive()) {
            throw new AssertionError("WireMock stop did not finish within " + STOP_WATCHDOG_SECONDS + " s");
        }
    }

    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private OutboxEventRecorder recorder;
    @Autowired private OutboxRepository outbox;
    @Autowired private OutboxFailurePolicy policy;
    @Autowired private PlatformTransactionManager txManager;

    @Value("${local.server.port}")
    private int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final StringBuilder out = new StringBuilder();
    private final StringBuilder plans = new StringBuilder();
    /** 후보별 정합성 지문 (같아야 한다) */
    private final Map<String, String> fingerprints = new LinkedHashMap<>();

    private record Login(long id, String token) {
    }

    // ================================================================== 진입점

    @Test
    @EnabledIfEnvironmentVariable(named = "P6_V6_MEASURE", matches = "true")
    void compare() throws Exception {
        long t0 = System.nanoTime();
        try {
            line("# P6-6a outbox index comparison (synthetic, soloproject_test, WireMock)");
            line("flyway history before: %s", flywayHistory());
            line("indexes on outbox_events before: %s", indexes());
            line("flyway V6: %s", jdbcTemplate.queryForList(
                    "SELECT version, description, success FROM flyway_schema_history WHERE version = '6'"));
            line("V6 index def: %s", jdbcTemplate.queryForObject("SELECT pg_get_indexdef(?::regclass)", String.class, V6_INDEX));
            variant("V6", null);
            line("\n# consistency fingerprint (compare with P6-6a baseline: caae2498)");
            fingerprints.forEach((k, v) -> line("%-10s %s", k, v));

            line("flyway history after: %s", flywayHistory());
            line("indexes on outbox_events after: %s", indexes());
            line("\n# total wall %.1f s", (System.nanoTime() - t0) / 1e9);
        } catch (Exception | AssertionError e) {
            line("MEASUREMENT FAILED: %s", e);
            throw e;
        } finally {
            P6SqlRecorder.on = false;
            dropCandidates();
            cleanup();
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
            Files.writeString(EXPLAIN, plans.toString(), StandardCharsets.UTF_8);
        }
    }

    private void variant(String name, String ddl) throws Exception {
        line("\n\n================ VARIANT %s %s ================", name, ddl == null ? "(no candidate index)" : ddl);
        resetDb();
        Login u = signup("idx-u@perf.test");          // 거래 5만
        Login s = signup("idx-s@perf.test");          // 거래 1천 (작은 사용자)
        Login o = signup("idx-o@perf.test");          // 다른 사용자 거래 5만
        seedUser(u.id(), 50_000, "U");
        seedUser(s.id(), 1_000, "S");
        seedUser(o.id(), 50_000, "O");
        seedBacklog(u.id());
        jdbcTemplate.execute("ANALYZE users");
        jdbcTemplate.execute("ANALYZE transactions");
        jdbcTemplate.execute("ANALYZE outbox_events");
        jdbcTemplate.execute("ANALYZE outbox_recoveries");
        jdbcTemplate.execute("ANALYZE monthly_pattern_snapshots");
        jdbcTemplate.execute("ANALYZE financial_profiles");
        jdbcTemplate.execute("ANALYZE import_batches");
        line("outbox by status: %s", jdbcTemplate.queryForList("SELECT status, count(*) AS n, count(*) FILTER (WHERE user_id = "
                + u.id() + ") AS u FROM outbox_events GROUP BY 1 ORDER BY 1"));
        line("outbox rows=%,d recoveries=%,d tx=%,d", count("outbox_events"), count("outbox_recoveries"),
                count("transactions"));
        String idxName = V6_INDEX;
        if (ddl != null) {
            long c0 = System.nanoTime();
            jdbcTemplate.execute(ddl);
            idxName = ddl.split(" ")[2];
            line("CREATE INDEX %s: %.1f ms, size=%s (%,d bytes), table size=%s", idxName, (System.nanoTime() - c0) / 1e6,
                    jdbcTemplate.queryForObject("SELECT pg_size_pretty(pg_relation_size(?::regclass))", String.class, idxName),
                    jdbcTemplate.queryForObject("SELECT pg_relation_size(?::regclass)", Long.class, idxName),
                    jdbcTemplate.queryForObject("SELECT pg_size_pretty(pg_relation_size('outbox_events'))", String.class));
        }
        line("all outbox index sizes: %s", jdbcTemplate.queryForList("""
                SELECT indexrelname AS idx, pg_relation_size(indexrelid) AS bytes FROM pg_stat_user_indexes
                 WHERE relname = 'outbox_events' ORDER BY 1"""));
        resetFake();

        StringBuilder fp = new StringBuilder();
        pendingSqlStates(name, u, fp);
        integrityStates(name, u, fp);
        apiComparison(name, u, s, fp, idxName);
        writeCosts(name);
        fingerprints.put(name, Integer.toHexString(fp.toString().hashCode()) + " " + fp);
        line("index usage counters: %s", jdbcTemplate.queryForList(
                "SELECT indexrelname, idx_scan, idx_tup_read FROM pg_stat_user_indexes WHERE relname = 'outbox_events' "
                        + "ORDER BY 1"));
    }

    // ================================================================== ① PendingAnalysis SQL (실제 바인딩)

    private void pendingSqlStates(String variant, Login u, StringBuilder fp) throws SQLException {
        String[][] states = {
            {"none", null},
            {"u-pending-now", "PENDING', now()"},
            {"u-processing", "PROCESSING"},
            {"u-pending-future", "PENDING', now() + interval '1 hour'"},
            {"u-forecast-pending-only", "FORECAST"}};
        for (String[] st : states) {
            insertUserEvent(u.id(), st[1]);
            boolean result = jdbcTemplate.queryForObject(PENDING_SQL, Boolean.class, u.id());
            fp.append(st[0]).append('=').append(result).append(';');
            explainBound(variant + " PendingAnalysis " + st[0], PENDING_SQL, u.id());
            if (st[0].equals("none")) {
                genericVsCustom(variant, u.id());
                microBench(variant + " PendingAnalysis JDBC prepared (none)", PENDING_SQL, u.id(), 500);
            }
            jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = md5('p66a-u-state')::uuid");
        }
        // 다른 사용자에게만 backlog: backlog 사용자 한 명(PENDING 100건 보유)의 결과·계획
        long bk = jdbcTemplate.queryForObject("SELECT min(id) FROM users WHERE email LIKE 'bk%@perf.test'", Long.class);
        fp.append("backlogUser=").append(jdbcTemplate.queryForObject(PENDING_SQL, Boolean.class, bk)).append(';');
        explainBound(variant + " PendingAnalysis backlog user (has PENDING)", PENDING_SQL, bk);
    }

    private void insertUserEvent(long user, String spec) {
        if (spec == null) {
            return;
        }
        switch (spec) {
            case "PROCESSING" -> jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, "
                    + "event_type, payload, status, claim_token, locked_until) VALUES (md5('p66a-u-state')::uuid, 'TRANSACTION', 1, ?, "
                    + "'AnomalyCheckRequested', '{\"trigger\":\"x\"}', 'PROCESSING', md5('p66a-tok')::uuid, now() + interval '2 minutes')",
                    user);
            case "FORECAST" -> jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, "
                    + "event_type, payload, status) VALUES (md5('p66a-u-state')::uuid, 'TRANSACTION', 1, ?, 'ForecastRequested', "
                    + "'{\"trigger\":\"x\"}', 'PENDING')", user);
            default -> jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, "
                    + "payload, status, next_retry_at) VALUES (md5('p66a-u-state')::uuid, 'TRANSACTION', 1, ?, "
                    + "'ClassificationRequested', '{\"trigger\":\"x\"}', '" + spec + ")", user);
        }
    }

    /** 같은 문장을 PREPARE로 고정하고 plan_cache_mode(세션 설정)를 바꿔 custom·generic 계획을 각각 본다 */
    private void genericVsCustom(String variant, long user) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            try (Statement st = c.createStatement()) {
                st.execute("PREPARE p66a_pending(bigint) AS " + PENDING_SQL.replace("?", "$1"));
                for (String mode : List.of("force_custom_plan", "force_generic_plan")) {
                    st.execute("SET plan_cache_mode = " + mode);
                    plans.append("\n----- ").append(variant).append(" PREPARE/EXECUTE ").append(mode).append('\n');
                    try (ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) EXECUTE p66a_pending(" + user + ")")) {
                        while (rs.next()) {
                            plans.append(rs.getString(1)).append('\n');
                        }
                    }
                }
                st.execute("RESET plan_cache_mode");
                st.execute("DEALLOCATE p66a_pending");
            }
        }
    }

    /** 실제 JDBC PreparedStatement 반복 실행 (pgjdbc는 5회째부터 서버 측 prepared statement를 쓴다) */
    private void microBench(String label, String sql, long user, int reps) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            TestDatabaseGuard.verifyConnection(c);
            ps.setLong(1, user);
            for (int i = 0; i < 20; i++) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
            }
            long[] ns = new long[reps];
            for (int i = 0; i < reps; i++) {
                long s = System.nanoTime();
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
                ns[i] = System.nanoTime() - s;
            }
            line("[SQL-TIME] %-60s n=%d %s", label, reps, pct(ns));
        }
    }

    // ================================================================== ② 정합성 조회 (DEAD)

    private void integrityStates(String variant, Login u, StringBuilder fp) throws SQLException {
        String integritySql = captureSql(() -> call("GET", "/api/v1/me/forecast", null, u.token()), "outbox_recoveries r WHERE");
        if (integritySql == null) {
            throw new IllegalStateException("integrity SQL not captured");
        }
        Object[] args = {u.id(), u.id(), u.id(), u.id(), u.id(), u.id()};
        fp.append("integrity.none=").append(jdbcTemplate.queryForMap(integritySql, args).values()).append(';');
        explainBound(variant + " AnalysisIntegrity none", integritySql, args);
        microBench6(variant + " AnalysisIntegrity JDBC prepared (none)", integritySql, u.id(), 300);
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status, "
                + "retry_count, last_error, dead_at) VALUES (md5('p66a-u-dead')::uuid, 'TRANSACTION', 1, ?, 'ClassificationRequested', "
                + "'{\"trigger\":\"x\"}', 'DEAD', 5, 'SERVER_ERROR:500', now())", u.id());
        fp.append("integrity.unlinkedDead=").append(jdbcTemplate.queryForMap(integritySql, args).values()).append(';');
        explainBound(variant + " AnalysisIntegrity unlinked DEAD", integritySql, args);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = md5('p66a-u-dead')::uuid");
    }

    private void microBench6(String label, String sql, long user, int reps) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            TestDatabaseGuard.verifyConnection(c);
            for (int i = 1; i <= 6; i++) {
                ps.setLong(i, user);
            }
            for (int i = 0; i < 20; i++) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
            }
            long[] ns = new long[reps];
            for (int i = 0; i < reps; i++) {
                long s = System.nanoTime();
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
                ns[i] = System.nanoTime() - s;
            }
            line("[SQL-TIME] %-60s n=%d %s", label, reps, pct(ns));
        }
    }

    private String captureSql(Supplier<HttpRes> call, String contains) {
        P6SqlRecorder.start();
        call.get();
        String found = null;
        for (P6SqlRecorder.Event e : P6SqlRecorder.stop()) {
            if (e.kind() == P6SqlRecorder.Kind.EXECUTE && e.sql().contains(contains)) {
                found = e.sql();
            }
        }
        FAKE.requests.clear();
        return found;
    }

    // ================================================================== ③ API 전후

    private void apiComparison(String variant, Login u, Login s, StringBuilder fp, String idxName) throws Exception {
        String sim = "{\"currentBalance\":2000000}";
        String sal = "{\"requestedMonthlyIncome\":3500000}";
        long scans0 = idxName == null ? 0 : idxScans(idxName);
        int http0 = FAKE.calls.get();
        P6SqlRecorder.start();
        HttpRes f = call("GET", "/api/v1/me/forecast", null, u.token());
        List<P6SqlRecorder.Event> ev = P6SqlRecorder.stop();
        FAKE.requests.clear();
        long sqlCount = ev.stream().filter(e -> e.kind() == P6SqlRecorder.Kind.EXECUTE && e.thread().startsWith("http-nio")).count();
        long pendingCount = ev.stream().filter(e -> e.kind() == P6SqlRecorder.Kind.EXECUTE && e.thread().startsWith("http-nio")
                && e.sql().contains("event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')")).count();
        line("[SQL] GET forecast (5만) status=%d businessSQL=%d pendingAnalysisSQL=%d analyticsHTTP=%d", f.status(), sqlCount,
                pendingCount, FAKE.calls.get() - http0);
        fp.append("forecastU=").append(f.status()).append(':')
                .append(Integer.toHexString(stripComputed(f.body()).hashCode())).append(';');
        fp.append("forecastS=").append(Integer.toHexString(stripComputed(
                call("GET", "/api/v1/me/forecast", null, s.token()).body()).hashCode())).append(';');
        fp.append("runwayU=").append(Integer.toHexString(stripComputed(
                call("GET", "/api/v1/me/runway", null, u.token()).body()).hashCode())).append(';');
        fp.append("salaryU=").append(Integer.toHexString(stripComputed(
                call("POST", "/api/v1/me/income-simulations", sal, u.token()).body()).hashCode())).append(';');
        FAKE.requests.clear();

        timeIt(variant + " GET forecast 5만", 20, 100, () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        timeIt(variant + " GET runway 5만", 20, 100, () -> call("GET", "/api/v1/me/runway", null, u.token()), 200);
        timeIt(variant + " POST runway/simulations 5만", 20, 100,
                () -> call("POST", "/api/v1/me/runway/simulations", sim, u.token()), 200);
        timeIt(variant + " POST income-simulations 5만", 20, 100,
                () -> call("POST", "/api/v1/me/income-simulations", sal, u.token()), 200);
        timeIt(variant + " GET forecast 1천", 20, 100, () -> call("GET", "/api/v1/me/forecast", null, s.token()), 200);
        concurrent(variant + " same user GET forecast 5만 c=10", 10, 10,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()));
        // 503 (사용자 PENDING) 계약
        insertUserEvent(u.id(), "PENDING', now()");
        HttpRes p = call("GET", "/api/v1/me/forecast", null, u.token());
        fp.append("pending503=").append(p.status()).append(';');
        timeIt(variant + " GET forecast 503 (user PENDING)", 20, 100,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 503);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = md5('p66a-u-state')::uuid");
        if (idxName != null) {
            Thread.sleep(1_500);   // 통계 누적기 반영 대기
            line("candidate index %s idx_scan during API block: %,d", idxName, idxScans(idxName) - scans0);
        }
    }

    private long idxScans(String idx) {
        return jdbcTemplate.queryForObject("SELECT coalesce(idx_scan, 0) FROM pg_stat_user_indexes WHERE indexrelname = ?",
                Long.class, idx);
    }

    // ================================================================== ④ outbox 쓰기 비용 (운영 코드 경로)

    private void writeCosts(String variant) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        List<Long> users = jdbcTemplate.queryForList("SELECT id FROM users WHERE email LIKE 'bk%@perf.test' ORDER BY id", Long.class);
        // INSERT: 이벤트 2,000건, 각각 한 트랜잭션
        long[] ins = new long[2_000];
        for (int i = 0; i < ins.length; i++) {
            long uid = users.get(i % users.size());
            int k = i;
            long s = System.nanoTime();
            tx.executeWithoutResult(t -> recorder.record(uid, "TRANSACTION", 900_000 + k, OutboxEventType.ClassificationRequested,
                    Map.of("trigger", "MANUAL_CREATED")));
            ins[i] = System.nanoTime() - s;
        }
        line("[WRITE] %-44s n=%d %s", variant + " INSERT record()", ins.length, pct(ins));
        EnumSet<OutboxEventType> all = EnumSet.allOf(OutboxEventType.class);
        long[] claim = new long[600];
        long[] publish = new long[200];
        long[] retry = new long[200];
        long[] dead = new long[200];
        int ci = 0;
        int pi = 0;
        int ri = 0;
        int di = 0;
        for (int i = 0; i < claim.length; i++) {
            long s = System.nanoTime();
            OutboxRepository.ClaimResult r = tx.execute(t -> outbox.claim(all, Duration.ofSeconds(120), 5));
            claim[ci++] = System.nanoTime() - s;
            if (!(r instanceof OutboxRepository.Claimed c)) {
                throw new IllegalStateException("claim returned " + r);
            }
            s = System.nanoTime();
            switch (i % 3) {
                case 0 -> {
                    tx.execute(t -> outbox.publish(c.event()));                                    // PROCESSING → PUBLISHED
                    publish[pi++] = System.nanoTime() - s;
                }
                case 1 -> {
                    tx.execute(t -> outbox.recordFailure(c.event(), policy, new OutboxFailurePolicy.Fail(   // → PENDING(재시도)
                            OutboxErrorCode.SERVER_ERROR, OutboxFailurePolicy.lastError(OutboxErrorCode.SERVER_ERROR, "500"),
                            Duration.ZERO)));
                    retry[ri++] = System.nanoTime() - s;
                }
                default -> {
                    tx.execute(t -> outbox.recordFailure(c.event(), policy, new OutboxFailurePolicy.Fail(   // → DEAD(영구 오류)
                            OutboxErrorCode.INVALID_REQUEST, OutboxFailurePolicy.lastError(OutboxErrorCode.INVALID_REQUEST, "400"),
                            Duration.ZERO)));
                    dead[di++] = System.nanoTime() - s;
                }
            }
        }
        line("[WRITE] %-44s n=%d %s", variant + " claim() PENDING→PROCESSING", claim.length, pct(claim));
        line("[WRITE] %-44s n=%d %s", variant + " publish() PROCESSING→PUBLISHED", publish.length, pct(publish));
        line("[WRITE] %-44s n=%d %s", variant + " recordFailure() →PENDING", retry.length, pct(retry));
        line("[WRITE] %-44s n=%d %s", variant + " recordFailure() →DEAD", dead.length, pct(dead));
        try {
            explainSql(variant + " relay claim SELECT", """
                    SELECT o.id, o.status, o.retry_count FROM outbox_events o
                     WHERE o.event_type IN ('ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested')
                       AND ((o.status = 'PENDING' AND o.next_retry_at <= now())
                            OR (o.status = 'PROCESSING' AND o.locked_until <= now()))
                       AND NOT EXISTS (SELECT 1 FROM outbox_events p
                                        WHERE p.user_id = o.user_id AND p.status = 'PROCESSING' AND p.locked_until > now())
                     ORDER BY o.id
                     LIMIT 1
                     FOR UPDATE OF o SKIP LOCKED""");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================== 공통

    private void explainBound(String label, String sql, Object... args) throws SQLException {
        plans.append("\n----- ").append(label).append('\n').append("params: ").append(Arrays.toString(args)).append('\n');
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setLong(i + 1, (Long) args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        plans.append(rs.getString(1)).append('\n');
                    }
                }
            }
        }
    }

    private void explainSql(String label, String sql) throws SQLException {
        plans.append("\n----- ").append(label).append('\n');
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            c.setAutoCommit(false);
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
                while (rs.next()) {
                    plans.append(rs.getString(1)).append('\n');
                }
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
        }
    }

    private record HttpRes(int status, String body, long nanos) {
    }

    private HttpRes call(String method, String path, String body, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(60));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        long s = System.nanoTime();
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new HttpRes(r.statusCode(), r.body(), System.nanoTime() - s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void timeIt(String label, int warmup, int reps, Supplier<HttpRes> call, int expect) {
        for (int i = 0; i < warmup; i++) {
            call.get();
            FAKE.requests.clear();
        }
        int http0 = FAKE.calls.get();
        long[] ns = new long[reps];
        int ok = 0;
        for (int i = 0; i < reps; i++) {
            HttpRes r = call.get();
            FAKE.requests.clear();
            ns[i] = r.nanos();
            if (r.status() == expect) {
                ok++;
            }
        }
        line("[TIME] %-44s n=%d ok=%d %s analyticsHTTP=%d CB=%s", label, reps, ok, pct(ns), FAKE.calls.get() - http0,
                analyticsClient.circuitBreaker().getState());
    }

    private void concurrent(String label, int threads, int perThread, Supplier<HttpRes> task) throws Exception {
        int http0 = FAKE.calls.get();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<HttpRes>>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(ex.submit(() -> {
                go.await();
                List<HttpRes> rs = new ArrayList<>();
                for (int i = 0; i < perThread; i++) {
                    rs.add(task.get());
                    FAKE.requests.clear();
                }
                return rs;
            }));
        }
        go.countDown();
        List<HttpRes> all = new ArrayList<>();
        for (Future<List<HttpRes>> f : fs) {
            all.addAll(f.get(10, TimeUnit.MINUTES));
        }
        ex.shutdownNow();
        long ok = all.stream().filter(r -> r.status() == 200).count();
        line("[CONC] %-44s n=%d ok=%d %s analyticsHTTP=%d", label, all.size(), ok,
                pct(all.stream().mapToLong(HttpRes::nanos).toArray()), FAKE.calls.get() - http0);
    }

    private static String pct(long[] ns) {
        long[] s = ns.clone();
        Arrays.sort(s);
        return String.format("min=%.2f p50=%.2f p95=%.2f p99=%.2f max=%.2f ms", s[0] / 1e6, s[idx(s, 0.50)] / 1e6,
                s[idx(s, 0.95)] / 1e6, s[idx(s, 0.99)] / 1e6, s[s.length - 1] / 1e6);
    }

    private static int idx(long[] s, double q) {
        return Math.min(s.length - 1, (int) Math.ceil(q * s.length) - 1);
    }

    private static String stripComputed(String body) {
        return body.replaceAll("\"computedAt\":\"[^\"]*\"", "");
    }

    private void resetFake() {
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        analyticsClient.circuitBreaker().reset();
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private List<Map<String, Object>> flywayHistory() {
        return jdbcTemplate.queryForList("SELECT version, checksum, success FROM flyway_schema_history ORDER BY installed_rank");
    }

    private List<String> indexes() {
        return jdbcTemplate.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'outbox_events' ORDER BY 1",
                String.class);
    }

    private void dropCandidates() {
        line("p66a candidate indexes present (must be empty): %s", jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE indexname LIKE 'p66a%'", String.class));
    }

    private void resetDb() throws SQLException {
        // 2026-12-08: 검사한 연결로 TRUNCATE (soloproject_test 한정·보존 표식·unitTest 금지)
        GuardedDatabaseReset.truncateAllExceptFlywayHistory(dataSource);
    }

    private void cleanup() {
        try {
            resetDb();
            line("cleanup: TRUNCATE done (test DB)");
        } catch (Exception e) {
            line("cleanup failed: %s", e.getClass().getName());
        }
    }

    private Login signup(String email) {
        HttpRes s = call("POST", "/api/v1/auth/signup", "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}",
                null);
        if (s.status() != 201) {
            throw new IllegalStateException("signup " + s.status());
        }
        String token = JSON.readTree(call("POST", "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}", null).body()).get("accessToken").asString();
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        markEmailVerified(userId);   // X6: 금융 API 사용 준비 (측정 로직 불변)
        return new Login(userId, token);
    }

    /** P6-6 {@code P6PerformanceMeasurement.seedUser}와 같은 규칙 (프로필·수집 기간·거래·스냅샷 2개) */
    private void seedUser(long user, int n, String tag) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 10000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 100000)""", user);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'perf.csv', md5('imp-' || ?) || md5('imp2-' || ?), 'perf.csv', 'COMPLETED',
                    DATE '2019-07-01', DATE '2019-09-30', 1345)""", user, tag, tag);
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
                       md5('p6-' || ? || '-' || g) || md5('q6-' || ? || '-' || g)
                  FROM (SELECT g, g % 100 AS k, DATE '2019-01-01' + (g % 287) AS d FROM generate_series(1, ?) g) s""",
                user, tag, tag, n);
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                SELECT ?, m::date, (m + interval '14 days')::date, 0, 0, 0, 250000, 30000.00, 1180000, '[]'::jsonb, 900000, 3, 92,
                       FALSE, 'rules-v4.1', now() - interval '1 hour', 1163125, 1.00
                  FROM unnest(ARRAY[DATE '2019-10-01', DATE '2019-09-01']) m""", user);
    }

    /** P6-6 {@code seedBacklog}와 같은 규칙 (backlog 사용자 200명, outbox 126,055행, 복구 1,005행, 스냅샷 4,800행) */
    private void seedBacklog(long u) {
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role)
                SELECT 'bk' || g || '@perf.test', 'not-a-login', 'ROLE_USER' FROM generate_series(1, ?) g""", BACKLOG_USERS);
        String bk = "(SELECT array_agg(id ORDER BY id) FROM users WHERE email LIKE 'bk%@perf.test')";
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, published_at, created_at) SELECT md5('pub-' || g)::uuid, 'TRANSACTION', g, (" + bk
                + ")[1 + g % " + BACKLOG_USERS + "], CASE g % 3 WHEN 0 THEN 'ClassificationRequested' WHEN 1 THEN "
                + "'AnomalyCheckRequested' ELSE 'ForecastRequested' END, '{\"trigger\":\"CSV_IMPORTED\"}', 'PUBLISHED', now(), "
                + "now() - (g % 1000) * interval '1 minute' FROM generate_series(1, 100000) g");
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, published_at) SELECT md5('upub-' || g)::uuid, 'TRANSACTION', g, ?, 'ForecastRequested', "
                + "'{\"trigger\":\"CSV_IMPORTED\"}', 'PUBLISHED', now() FROM generate_series(1, 1000) g", u);
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, next_retry_at) SELECT md5('pend-' || g)::uuid, 'TRANSACTION', g, (" + bk + ")[1 + g % "
                + BACKLOG_USERS + "], CASE WHEN g % 2 = 0 THEN 'ClassificationRequested' ELSE 'AnomalyCheckRequested' END, "
                + "'{\"trigger\":\"CSV_IMPORTED\"}', 'PENDING', now() + CASE WHEN g % 2 = 0 THEN interval '0' "
                + "ELSE interval '1 hour' END FROM generate_series(1, 20000) g");
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, claim_token, locked_until) SELECT md5('proc-' || g)::uuid, 'TRANSACTION', g, (" + bk + ")[1 + g % "
                + BACKLOG_USERS + "], 'ClassificationRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'PROCESSING', "
                + "md5('tok-' || g)::uuid, now() + interval '2 minutes' FROM generate_series(1, 50) g");
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, retry_count, last_error, dead_at) SELECT md5('dead-' || g)::uuid, 'TRANSACTION', g, (" + bk
                + ")[1 + g % " + BACKLOG_USERS + "], CASE WHEN g % 2 = 0 THEN 'ClassificationRequested' ELSE "
                + "'ForecastRequested' END, '{\"trigger\":\"CSV_IMPORTED\"}', 'DEAD', 5, 'SERVER_ERROR:500', now() "
                + "FROM generate_series(1, 5000) g");
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id, attempt,
                    status, failed_at, failed_at_source, next_attempt_at, hold_reason, root_recovered_at, forecast_result,
                    completed_at, created_at, updated_at)
                SELECT e.event_id, e.user_id, e.event_type, e.event_type, e.event_id, 0,
                       CASE WHEN s.k < 3 THEN 'WAITING' WHEN s.k < 8 THEN 'COMPLETED' ELSE 'MANUAL' END, now(), 'RECORDED',
                       CASE WHEN s.k < 3 THEN now() + interval '10 minutes' END, CASE WHEN s.k >= 8 THEN 'PERF_HOLD' END,
                       CASE WHEN s.k BETWEEN 3 AND 7 THEN now() END, CASE WHEN s.k BETWEEN 3 AND 7 THEN 'SAVED' END,
                       CASE WHEN s.k BETWEEN 3 AND 7 THEN now() END, now(), now()
                  FROM generate_series(1, 1000) g
                  JOIN outbox_events e ON e.event_id = md5('dead-' || g)::uuid
                  CROSS JOIN LATERAL (SELECT g % 10 AS k) s""");
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status, retry_count, last_error, dead_at) SELECT md5('udead-' || g)::uuid, 'TRANSACTION', g, ?, "
                + "'ClassificationRequested', '{\"trigger\":\"CSV_IMPORTED\"}', 'DEAD', 5, 'SERVER_ERROR:500', now() "
                + "FROM generate_series(1, 5) g", u);
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id, attempt,
                    status, failed_at, failed_at_source, root_recovered_at, forecast_result, completed_at, created_at, updated_at)
                SELECT md5('udead-' || g)::uuid, ?, 'ClassificationRequested', 'ClassificationRequested',
                       md5('udead-' || g)::uuid, 0, 'COMPLETED', now(), 'RECORDED', now(), 'SAVED', now(), now(), now()
                  FROM generate_series(1, 5) g""", u);
        jdbcTemplate.update("INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, "
                + "analysis_version, profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, "
                + "anomaly_total, basis_months, observed_days, analytics_version, generated_at, long_term_monthly_expense, "
                + "coverage_ratio) SELECT b.id, (DATE '2018-01-01' + m * interval '1 month')::date, "
                + "(DATE '2018-01-01' + m * interval '1 month')::date + 14, 0, 0, 0, 1, 1.00, 2, 0, 3, 92, 'rules-v4.1', "
                + "now(), 2, 1.00 FROM users b CROSS JOIN generate_series(0, 23) m WHERE b.email LIKE 'bk%@perf.test'");
    }

    // ================================================================== P6-6b 후속: 동시 요청 재측정 (계측 포함)

    /** WireMock 처리 시간·요청 본문 크기 (journal 없이 serve 이벤트 완료 시점에 모은다) */
    static final class WireTiming implements com.github.tomakehurst.wiremock.extension.ServeEventListener {
        final java.util.concurrent.ConcurrentLinkedQueue<int[]> events = new java.util.concurrent.ConcurrentLinkedQueue<>();

        @Override
        public String getName() {
            return "p6b-wire-timing";
        }

        @Override
        public void afterComplete(com.github.tomakehurst.wiremock.stubbing.ServeEvent e,
                                  com.github.tomakehurst.wiremock.extension.Parameters p) {
            com.github.tomakehurst.wiremock.common.Timing t = e.getTiming();
            int process = t == null || t.getProcessTime() == null ? -1 : t.getProcessTime();
            int serve = t == null || t.getServeTime() == null ? -1 : t.getServeTime();
            byte[] body = e.getRequest().getBody();
            events.add(new int[] {process, serve, body == null ? 0 : body.length});
        }
    }

    /** 한 구간의 자원 사용: 50ms 표본(시스템·프로세스 CPU, Hikari, 힙) + 시작·끝 차이(스레드별 CPU, GC, DB active_time) */
    private final class Probe implements AutoCloseable {
        private final com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean)
                java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        private final java.lang.management.ThreadMXBean threads = java.lang.management.ManagementFactory.getThreadMXBean();
        private final java.util.concurrent.ScheduledExecutorService sampler =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "p6b-probe");
                    t.setDaemon(true);
                    return t;
                });
        private final List<double[]> samples = java.util.Collections.synchronizedList(new ArrayList<>());
        private final com.zaxxer.hikari.HikariPoolMXBean pool;
        private final Map<String, Long> cpu0;
        private final long processCpu0;
        private final long gcCount0;
        private final long gcTime0;
        private final double[] db0;
        private final long wall0;

        Probe() throws SQLException {
            com.zaxxer.hikari.HikariPoolMXBean p = null;
            try {
                p = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean();
            } catch (SQLException | RuntimeException e) {
                line("hikari pool MXBean: unavailable (%s)", e.getClass().getSimpleName());
            }
            pool = p;
            TIMING.events.clear();
            db0 = dbStats();
            cpu0 = cpuByGroup();
            processCpu0 = os.getProcessCpuTime();
            gcCount0 = gcCount();
            gcTime0 = gcTime();
            wall0 = System.nanoTime();
            sampler.scheduleAtFixedRate(() -> {
                java.lang.management.MemoryUsage h = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                samples.add(new double[] {os.getCpuLoad(), os.getProcessCpuLoad(),
                    pool == null ? -1 : pool.getActiveConnections(), pool == null ? -1 : pool.getThreadsAwaitingConnection(),
                    h.getUsed() / 1048576.0});
            }, 0, 50, TimeUnit.MILLISECONDS);
        }

        private Map<String, Long> cpuByGroup() {
            Map<String, Long> m = new java.util.TreeMap<>();
            for (java.lang.management.ThreadInfo ti : threads.getThreadInfo(threads.getAllThreadIds())) {
                if (ti == null) {
                    continue;
                }
                long t = threads.getThreadCpuTime(ti.getThreadId());
                if (t > 0) {
                    m.merge(group(ti.getThreadName()), t, Long::sum);
                }
            }
            return m;
        }

        private String group(String name) {
            if (name.startsWith("http-nio")) {
                return "spring-http";
            }
            if (name.startsWith("qtp")) {
                return "wiremock-jetty";
            }
            if (name.startsWith("HttpClient") || name.startsWith("pool-") || name.equals("Test worker")) {
                return "load-client";
            }
            return "other-java";
        }

        private long gcCount() {
            return java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionCount).sum();
        }

        private long gcTime() {
            return java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(java.lang.management.GarbageCollectorMXBean::getCollectionTime).sum();
        }

        /** 통계 누적기는 세션별로 최대 약 10초 늦게 반영하므로 끝 값은 11초 기다린 뒤 읽는다 */
        private double[] dbStats() {
            Map<String, Object> r = jdbcTemplate.queryForMap("SELECT active_time, xact_commit, blks_hit, blks_read "
                    + "FROM pg_stat_database WHERE datname = current_database()");
            return new double[] {((Number) r.get("active_time")).doubleValue(), ((Number) r.get("xact_commit")).doubleValue(),
                ((Number) r.get("blks_hit")).doubleValue(), ((Number) r.get("blks_read")).doubleValue()};
        }

        String report(int requests) throws InterruptedException {
            long wall = System.nanoTime() - wall0;
            Map<String, Long> cpu1 = cpuByGroup();
            long processCpu = os.getProcessCpuTime() - processCpu0;
            long gcN = gcCount() - gcCount0;
            long gcMs = gcTime() - gcTime0;
            sampler.shutdownNow();
            List<int[]> wire = new ArrayList<>(TIMING.events);
            Thread.sleep(11_000);
            double[] db1 = dbStats();
            StringBuilder b = new StringBuilder();
            double[] sysCpu = column(0);
            double[] procCpu = column(1);
            double[] active = column(2);
            double[] waiting = column(3);
            double[] heap = column(4);
            b.append(String.format("    wall=%.0f ms, throughput=%.1f req/s, samples=%d%n", wall / 1e6, requests / (wall / 1e9),
                    samples.size()));
            b.append(String.format("    system CPU avg=%.0f%% max=%.0f%% | test JVM CPU avg=%.0f%% max=%.0f%% (of %d logical CPUs)%n",
                    avg(sysCpu) * 100, max(sysCpu) * 100, avg(procCpu) * 100, max(procCpu) * 100,
                    Runtime.getRuntime().availableProcessors()));
            b.append(String.format("    test JVM CPU time=%.0f ms (%.1f ms/req); by thread group:", processCpu / 1e6,
                    processCpu / 1e6 / requests));
            long javaSum = 0;
            for (Map.Entry<String, Long> e : cpu1.entrySet()) {
                long d = e.getValue() - cpu0.getOrDefault(e.getKey(), 0L);
                javaSum += d;
                b.append(String.format(" %s=%.0f ms (%.1f/req)", e.getKey(), d / 1e6, d / 1e6 / requests));
            }
            b.append(String.format(" non-Java-thread(GC·JIT 등)=%.0f ms%n", (processCpu - javaSum) / 1e6));
            b.append(String.format("    GC: collections=%d, pause/collection time=%d ms; heap used avg=%.0f max=%.0f MB (max heap %.0f MB)%n",
                    gcN, gcMs, avg(heap), max(heap), Runtime.getRuntime().maxMemory() / 1048576.0));
            b.append(String.format("    Hikari: active avg=%.1f max=%.0f, threadsAwaitingConnection avg=%.2f max=%.0f (pool max %s)%n",
                    avg(active), max(active), avg(waiting), max(waiting),
                    pool == null ? "?" : jdbcTemplate.queryForObject("SHOW max_connections", String.class) + " server / 10 app"));
            b.append(String.format("    DB: active_time=%.1f ms (%.2f ms/req), commits=%.0f, blks_hit=%.0f, blks_read=%.0f%n",
                    db1[0] - db0[0], (db1[0] - db0[0]) / requests, db1[1] - db0[1], db1[2] - db0[2], db1[3] - db0[3]));
            if (wire.isEmpty()) {
                b.append("    WireMock timing: no serve events captured\n");
            } else {
                long[] proc = wire.stream().mapToLong(w -> w[0]).toArray();
                long[] serve = wire.stream().mapToLong(w -> w[1]).toArray();
                long bytes = wire.stream().mapToLong(w -> w[2]).sum();
                Arrays.sort(proc);
                Arrays.sort(serve);
                b.append(String.format("    WireMock: requests=%d, processTime p50=%d p95=%d max=%d ms, serveTime p50=%d p95=%d max=%d ms,"
                        + " request body avg=%,d bytes%n", wire.size(), proc[idx(proc, 0.5)], proc[idx(proc, 0.95)],
                        proc[proc.length - 1], serve[idx(serve, 0.5)], serve[idx(serve, 0.95)], serve[serve.length - 1],
                        bytes / wire.size()));
            }
            return b.toString();
        }

        private double[] column(int i) {
            synchronized (samples) {
                return samples.stream().mapToDouble(s -> s[i]).filter(v -> v >= 0).toArray();
            }
        }

        private double avg(double[] v) {
            return v.length == 0 ? Double.NaN : Arrays.stream(v).average().orElse(Double.NaN);
        }

        private double max(double[] v) {
            return v.length == 0 ? Double.NaN : Arrays.stream(v).max().orElse(Double.NaN);
        }

        @Override
        public void close() {
            sampler.shutdownNow();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P6_V6_CONC", matches = "true")
    void concurrencyRecheck() throws Exception {
        stopReport = CONC_REPORT;
        long t0 = System.nanoTime();
        try {
            line("# P6-6b follow-up: concurrency recheck on V6 schema (synthetic, soloproject_test, WireMock)");
            line("flyway history: %s", flywayHistory());
            line("indexes on outbox_events: %s", indexes());
            line("JVM: %s, max heap=%.0f MB, logical CPUs=%d, Hikari max pool=10 (app setting, unchanged)",
                    System.getProperty("java.version"), Runtime.getRuntime().maxMemory() / 1048576.0,
                    Runtime.getRuntime().availableProcessors());
            resetDb();
            Login u = signup("idx-u@perf.test");          // 거래 5만
            Login s = signup("idx-s@perf.test");          // 거래 1천
            Login o = signup("idx-o@perf.test");          // 다른 사용자 거래 5만
            seedUser(u.id(), 50_000, "U");
            seedUser(s.id(), 1_000, "S");
            seedUser(o.id(), 50_000, "O");
            seedBacklog(u.id());
            analyzeAll();
            line("outbox rows=%,d recoveries=%,d tx=%,d (P6-6a·P6-6b와 같은 규칙)", count("outbox_events"),
                    count("outbox_recoveries"), count("transactions"));
            resetFake();
            // 준비: JIT·연결·서킷 상태를 맞춘다 (기록하지 않음)
            for (int i = 0; i < 30; i++) {
                call("GET", "/api/v1/me/forecast", null, u.token());
                FAKE.requests.clear();
            }
            for (int round = 1; round <= 3; round++) {
                line("\n================ ROUND %d ================", round);
                measured("R" + round + " single GET forecast 5만", 1, 50, () -> call("GET", "/api/v1/me/forecast", null,
                        u.token()));
                measured("R" + round + " same user c=5", 5, 10, () -> call("GET", "/api/v1/me/forecast", null, u.token()));
                measured("R" + round + " same user c=10", 10, 10, () -> call("GET", "/api/v1/me/forecast", null, u.token()));
            }
            // 다른 사용자 10명(각 5만): 같은 사용자 경합과 일반 CPU 처리량을 구분하기 위해 마지막에 사용자 8명을 더 넣는다
            List<Login> ten = new ArrayList<>(List.of(u, o));
            for (int i = 1; i <= 8; i++) {
                Login x = signup("idx-x" + i + "@perf.test");
                seedUser(x.id(), 50_000, "X" + i);
                ten.add(x);
            }
            analyzeAll();
            line("\nadded 8 users (5만 each) for different-user run: tx=%,d", count("transactions"));
            for (Login x : ten) {
                for (int i = 0; i < 3; i++) {
                    call("GET", "/api/v1/me/forecast", null, x.token());
                    FAKE.requests.clear();
                }
            }
            java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
            ThreadLocal<Login> mine = ThreadLocal.withInitial(() -> ten.get(next.getAndIncrement() % ten.size()));
            for (int round = 1; round <= 2; round++) {
                measured("D" + round + " single GET forecast 5만 (user o)", 1, 50,
                        () -> call("GET", "/api/v1/me/forecast", null, o.token()));
                measured("D" + round + " different users c=10", 10, 10,
                        () -> call("GET", "/api/v1/me/forecast", null, mine.get().token()));
            }
            line("\nCB state at end: %s", analyticsClient.circuitBreaker().getState());
            line("indexes on outbox_events after: %s", indexes());
            dropCandidates();
            line("\n# total wall %.1f s", (System.nanoTime() - t0) / 1e9);
        } catch (Exception | AssertionError e) {
            line("MEASUREMENT FAILED: %s", e);
            throw e;
        } finally {
            cleanup();
            Files.createDirectories(CONC_REPORT.getParent());
            Files.writeString(CONC_REPORT, out.toString(), StandardCharsets.UTF_8);
        }
    }

    private void analyzeAll() {
        for (String t : List.of("users", "transactions", "outbox_events", "outbox_recoveries", "monthly_pattern_snapshots",
                "financial_profiles", "import_batches")) {
            jdbcTemplate.execute("ANALYZE " + t);
        }
    }

    /** threads=1이면 순차 n회, 아니면 threads개 스레드가 각각 perThread회. 응답 시간과 구간 자원 사용을 함께 기록한다 */
    private void measured(String label, int threads, int perThread, Supplier<HttpRes> task) throws Exception {
        int http0 = FAKE.calls.get();
        List<HttpRes> all = new ArrayList<>();
        String res;
        try (Probe probe = new Probe()) {
            if (threads == 1) {
                for (int i = 0; i < perThread; i++) {
                    all.add(task.get());
                    FAKE.requests.clear();
                }
            } else {
                ExecutorService ex = Executors.newFixedThreadPool(threads);
                try {
                    CountDownLatch go = new CountDownLatch(1);
                    List<Future<List<HttpRes>>> fs = new ArrayList<>();
                    for (int t = 0; t < threads; t++) {
                        fs.add(ex.submit(() -> {
                            go.await();
                            List<HttpRes> rs = new ArrayList<>();
                            for (int i = 0; i < perThread; i++) {
                                rs.add(task.get());
                                FAKE.requests.clear();
                            }
                            return rs;
                        }));
                    }
                    go.countDown();
                    for (Future<List<HttpRes>> f : fs) {
                        all.addAll(f.get(10, TimeUnit.MINUTES));
                    }
                } finally {
                    ex.shutdownNow();
                }
            }
            res = probe.report(all.size());
        }
        long ok = all.stream().filter(r -> r.status() == 200).count();
        line("[MEAS] %-40s n=%d ok=%d (%.0f%%) %s analyticsHTTP=%d CB=%s", label, all.size(), ok, 100.0 * ok / all.size(),
                pct(all.stream().mapToLong(HttpRes::nanos).toArray()), FAKE.calls.get() - http0,
                analyticsClient.circuitBreaker().getState());
        out.append(res);
        System.out.print(res);
    }

    private void line(String fmt, Object... args) {
        String s = args.length == 0 ? fmt : String.format(fmt, args);
        out.append(s).append('\n');
        System.out.println("[P6-6b] " + s);
    }
}
