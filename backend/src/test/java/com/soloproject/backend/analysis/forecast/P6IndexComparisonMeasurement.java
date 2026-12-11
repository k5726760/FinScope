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
 * P6-6a outbox 인덱스 후보 비교 (선택 실행: {@code P6_INDEX_COMPARE=true}일 때만, 없으면 SKIP). 정확성 테스트가 아니라 측정 기록이다.
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}만. 후보마다 TRUNCATE → P6-6과 같은 규칙의 합성 데이터 → ANALYZE → 후보 인덱스
 *       하나만 CREATE(커밋, 실제 HTTP 요청도 쓰게) → 측정 → DROP. 이름은 모두 {@code p66a_} 접두어. Flyway 인덱스는 건드리지 않는다.</li>
 *   <li>Analytics: WireMock + 기존 가짜 예측기(요청 수는 가짜 예측기의 호출 카운터로 센다, journal 끔).</li>
 *   <li>쓰기 비용: 운영 코드 경로({@link OutboxEventRecorder#record}, {@link OutboxRepository#claim}·{@code publish}·
 *       {@code recordFailure})를 그대로 부른다.</li>
 * </ul>
 * 결과: {@code build/reports/p6a-index-comparison.txt}·{@code p6a-index-explain.txt}.
 */
@Import(P6SqlRecorder.Config.class)
class P6IndexComparisonMeasurement extends HttpApiTest {

    private static final Path REPORT = Path.of("build", "reports", "p6a-index-comparison.txt");
    private static final Path EXPLAIN = Path.of("build", "reports", "p6a-index-explain.txt");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    private static final String PASSWORD = "Passw0rd!demo";
    private static final int BACKLOG_USERS = 200;
    private static final long STOP_WATCHDOG_SECONDS = 60;

    static final String PENDING_SQL = """
            SELECT EXISTS (SELECT 1 FROM outbox_events
                            WHERE user_id = ? AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                              AND status IN ('PENDING', 'PROCESSING'))""";   // PendingAnalysis와 같은 문장

    /** 후보: 이름 → DDL (null = 인덱스 없음 기준선). 하나씩만 만든다 */
    private static final Map<String, String> VARIANTS = new LinkedHashMap<>();

    static {
        VARIANTS.put("baseline", null);
        VARIANTS.put("A", "CREATE INDEX p66a_a_user_pending ON outbox_events (user_id) "
                + "WHERE status IN ('PENDING', 'PROCESSING')");
        VARIANTS.put("B", "CREATE INDEX p66a_b_user_type_pending ON outbox_events (user_id, event_type) "
                + "WHERE status IN ('PENDING', 'PROCESSING')");
        VARIANTS.put("C", "CREATE INDEX p66a_c_user_analysis_pending ON outbox_events (user_id) "
                + "WHERE status IN ('PENDING', 'PROCESSING') "
                + "AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')");
        VARIANTS.put("D", "CREATE INDEX p66a_d_user_dead ON outbox_events (user_id) WHERE status = 'DEAD'");
        VARIANTS.put("baseline2", null);
    }

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE).disableRequestJournal());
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
        Thread stopper = new Thread(SERVER::stop, "p6a-wiremock-stop");
        stopper.setDaemon(true);
        long s = System.nanoTime();
        stopper.start();
        stopper.join(TimeUnit.SECONDS.toMillis(STOP_WATCHDOG_SECONDS));
        String r = stopper.isAlive() ? "wiremock stop: HUNG" : String.format("wiremock stop: OK in %.0f ms",
                (System.nanoTime() - s) / 1e6);
        Files.writeString(REPORT, r + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE,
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
    @EnabledIfEnvironmentVariable(named = "P6_INDEX_COMPARE", matches = "true")
    void compare() throws Exception {
        long t0 = System.nanoTime();
        try {
            line("# P6-6a outbox index comparison (synthetic, soloproject_test, WireMock)");
            line("flyway history before: %s", flywayHistory());
            line("indexes on outbox_events before: %s", indexes());
            for (Map.Entry<String, String> v : VARIANTS.entrySet()) {
                variant(v.getKey(), v.getValue());
            }
            line("\n# consistency fingerprints (must be identical across variants)");
            fingerprints.forEach((k, v) -> line("%-10s %s", k, v));
            line("fingerprints identical: %s", fingerprints.values().stream().distinct().count() == 1);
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
        String idxName = null;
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
        if (idxName != null) {
            line("index usage counters: %s", jdbcTemplate.queryForList(
                    "SELECT indexrelname, idx_scan, idx_tup_read FROM pg_stat_user_indexes WHERE relname = 'outbox_events' "
                            + "ORDER BY 1"));
            GuardedDatabaseReset.executeDestructive(dataSource, "DROP INDEX " + idxName);   // 2026-12-08 검사 후 실행
            line("DROP INDEX %s done", idxName);
        }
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
        try {
            for (String n : jdbcTemplate.queryForList("SELECT indexname FROM pg_indexes WHERE indexname LIKE 'p66a\\_%'",
                    String.class)) {
                GuardedDatabaseReset.executeDestructive(dataSource, "DROP INDEX " + n);   // 2026-12-08 검사 후 실행
                line("finally: dropped leftover %s", n);
            }
            line("candidate indexes left: %s", jdbcTemplate.queryForList(
                    "SELECT indexname FROM pg_indexes WHERE indexname LIKE 'p66a\\_%'", String.class));
        } catch (RuntimeException | SQLException e) {
            line("dropCandidates failed: %s", e.getClass().getName());
        }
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

    private void line(String fmt, Object... args) {
        String s = args.length == 0 ? fmt : String.format(fmt, args);
        out.append(s).append('\n');
        System.out.println("[P6-6a] " + s);
    }
}
