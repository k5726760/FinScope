package com.soloproject.backend.analysis.forecast;

import java.lang.management.ManagementFactory;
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
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.analysis.anomaly.AnomalyAlertWriter;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

/**
 * P6-6 SQL 실행 계획·쿼리 수·로컬 응답 시간 측정 (선택 실행: {@code P6_PERF_MEASURE=true}일 때만). 정확성 테스트가 아니라 측정 기록이다.
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}(기존 {@code PostgresIntegrationTest}·{@code TestDatabaseGuard} 경로). 합성 데이터만,
 *       결정적 규칙(generate_series·md5)으로 만든다. 끝나면 기존 정리 방식(TRUNCATE)으로 지운다.</li>
 *   <li>Analytics: WireMock + 기존 가짜 예측기({@link ForecastTestSupport.FakeForecaster}). 실제 FastAPI는 부르지 않는다.
 *       재시도 대기·서킷·타임아웃은 운영 기본값(1초·20건·3초) 그대로다.</li>
 *   <li>SQL 수: {@link P6SqlRecorder}(테스트 전용 DataSource 래퍼)로 실제 JDBC 실행 경계에서 센다. EXPLAIN은 기록한 SQL·파라미터를
 *       그대로 다시 실행한다(UPDATE는 트랜잭션 안에서 실행 후 ROLLBACK).</li>
 * </ul>
 * 결과: {@code build/reports/p6-performance.txt}(요약)·{@code build/reports/p6-explain.txt}(실행 계획 원문).
 */
@Import(P6SqlRecorder.Config.class)
class P6PerformanceMeasurement extends HttpApiTest {

    private static final Path REPORT = Path.of("build", "reports", "p6-performance.txt");
    private static final Path EXPLAIN = Path.of("build", "reports", "p6-explain.txt");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    private static final String PASSWORD = "Passw0rd!demo";
    private static final int BACKLOG_USERS = 200;

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE)   // 기존 P5·P6 테스트와 같은 기본 스레드 설정
                // 2차 실행(2026-12-02)에서 같은 JVM(-Xmx512m)이 OutOfMemoryError로 실패: WireMock 요청 기록(journal)이 받은 요청
                // 본문(1만 규모 예측 요청 1건 수백 KB)을 계속 보관한다. 이 측정은 journal을 쓰지 않으므로(호출 수는 가짜 예측기가 셈) 끈다.
                .disableRequestJournal());
        s.start();
        return s;
    }

    /** WireMock 정지 감시 한도. 넘기면 실패로 보고한다(성공 처리하지 않음) */
    private static final long STOP_WATCHDOG_SECONDS = 60;

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + java.util.UUID.randomUUID());
    }

    /**
     * 1차 실행(2026-12-02)에서 {@code SERVER.stop()}이 Jetty {@code ManagedSelector.doStop}의 무기한 대기에 걸려 테스트 JVM이 끝나지
     * 않았다(마지막 선택기 스레드가 {@code WEPoll.wait}에 남아 정지 요청을 처리하지 않음, 독립 재현 실패로 내부 원인 미확정).
     * 정지는 별도 데몬 스레드에서 하고 {@value #STOP_WATCHDOG_SECONDS}초 안에 끝나지 않으면 WireMock 스레드 상태를 남기고
     * {@link AssertionError}로 실패시킨다. 측정 결과 파일은 이미 {@code measure()}의 finally에서 쓴 뒤다.
     */
    @AfterAll
    static void stopServer() throws Exception {
        long s = System.nanoTime();
        Thread stopper = new Thread(SERVER::stop, "p6-wiremock-stop");
        stopper.setDaemon(true);
        stopper.start();
        stopper.join(TimeUnit.SECONDS.toMillis(STOP_WATCHDOG_SECONDS));
        String result;
        if (stopper.isAlive()) {
            StringBuilder dump = new StringBuilder();
            for (java.lang.management.ThreadInfo t : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) {
                if (t.getThreadName().startsWith("qtp") || t.getThreadName().equals("p6-wiremock-stop")) {
                    dump.append(t);
                }
            }
            result = "wiremock stop: HUNG after " + STOP_WATCHDOG_SECONDS + " s\n" + dump;
            Files.writeString(REPORT, "\n" + result, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            throw new AssertionError("WireMock stop did not finish within " + STOP_WATCHDOG_SECONDS + " s");
        }
        result = String.format("wiremock stop: OK in %.0f ms, isRunning=%s", (System.nanoTime() - s) / 1e6,
                SERVER.isRunning());
        System.out.println("[P6-6] " + result);
        Files.writeString(REPORT, result + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
    }

    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private AnomalyAlertWriter anomalyWriter;
    @Autowired private BudgetAlertWriter budgetWriter;

    @Value("${local.server.port}")
    private int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final StringBuilder out = new StringBuilder();
    private final StringBuilder plans = new StringBuilder();

    // ================================================================== 진입점

    @Test
    @EnabledIfEnvironmentVariable(named = "P6_PERF_MEASURE", matches = "true")
    void measure() throws Exception {
        long t0 = System.nanoTime();
        try {
            environment();
            for (int scale : new int[] {1_000, 10_000, 50_000}) {
                scale(scale, scale == 10_000);
            }
            line("\n# total wall %.1f s", (System.nanoTime() - t0) / 1e9);
        } catch (Exception | AssertionError e) {
            line("MEASUREMENT FAILED: %s", e);
            throw e;
        } finally {
            P6SqlRecorder.on = false;
            cleanup();
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
            Files.writeString(EXPLAIN, plans.toString(), StandardCharsets.UTF_8);
        }
    }

    // ================================================================== 환경

    private void environment() throws Exception {
        line("# P6-6 measurement (synthetic data, soloproject_test, WireMock fake analytics)");
        line("os=%s %s arch=%s cpus=%d", System.getProperty("os.name"), System.getProperty("os.version"),
                System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors());
        line("jvm=%s %s maxHeap=%dMB", System.getProperty("java.vm.name"), System.getProperty("java.version"),
                Runtime.getRuntime().maxMemory() >> 20);
        com.sun.management.OperatingSystemMXBean os =
                (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        line("physicalMemory=%dMB free=%dMB", os.getTotalMemorySize() >> 20, os.getFreeMemorySize() >> 20);
        line("postgres=%s", jdbcTemplate.queryForObject("SELECT version()", String.class));
        for (String s : List.of("max_connections", "shared_buffers", "work_mem", "effective_cache_size", "random_page_cost",
                "jit", "default_transaction_isolation")) {
            line("pg.%s=%s", s, jdbcTemplate.queryForObject("SELECT current_setting(?)", String.class, s));
        }
        line("db=%s user=%s", jdbcTemplate.queryForObject("SELECT current_database()", String.class),
                jdbcTemplate.queryForObject("SELECT current_user", String.class));
        HikariDataSource h = dataSource.unwrap(HikariDataSource.class);
        line("hikari maxPool=%d minIdle=%d connectionTimeout=%dms", h.getMaximumPoolSize(), h.getMinimumIdle(),
                h.getConnectionTimeout());
        line("analytics: base=WireMock 127.0.0.1, connect 1s, read 3s, retry max 2 attempts wait 1s, CB window 20 min 20 "
                + "fail 50%% open 30s (application.yml defaults, not overridden)");
        line("circuitBreaker bean identity=%s (same HttpAnalyticsClient bean is injected into relay stage handlers)",
                System.identityHashCode(analyticsClient.circuitBreaker()));
    }

    // ================================================================== 규모별

    private record Login(long id, String token) {
    }

    private void scale(int txPerUser, boolean full) throws Exception {
        line("\n\n================ SCALE tx/user=%,d %s ================", txPerUser, full ? "(full: alerts, concurrency, faults)" : "");
        resetDb();
        long seedStart = System.nanoTime();
        Login u = signup("perf-u@perf.test");
        Login o = signup("perf-o@perf.test");
        Login empty = signup("perf-empty@perf.test");
        long tSignup = System.nanoTime();
        seedUser(u.id(), txPerUser, "U");
        seedUser(o.id(), txPerUser, "O");
        int alerts = full ? 10_000 : 1_000;
        seedAlerts(u.id(), alerts, "U");
        seedAlerts(o.id(), alerts, "O");
        writerAlerts(u.id());
        seedBacklog(u.id(), o.id());
        List<Login> others = new ArrayList<>();
        if (full) {
            for (int i = 0; i < 10; i++) {
                Login x = signup("perf-c" + i + "@perf.test");
                seedUser(x.id(), 1_000, "C" + i);
                others.add(x);
            }
        }
        long seedEnd = System.nanoTime();
        line("seed: signup(bcrypt) %.1f s, data %.1f s", (tSignup - seedStart) / 1e9, (seedEnd - tSignup) / 1e9);
        statsAndAnalyze();
        rowCounts(u.id(), o.id());

        // ---- 예측·런웨이·급여 (ANALYTICS 경로, WireMock 정상 응답)
        resetFake();
        int reps = txPerUser >= 50_000 ? 30 : 100;
        int warm = txPerUser >= 50_000 ? 5 : 20;
        String sim = "{\"currentBalance\":2000000}";
        String sal = "{\"requestedMonthlyIncome\":3500000}";
        sqlAndPlans("GET forecast", () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        sqlAndPlans("GET runway", () -> call("GET", "/api/v1/me/runway", null, u.token()), 200);
        sqlAndPlans("POST runway/simulations", () -> call("POST", "/api/v1/me/runway/simulations", sim, u.token()), 200);
        sqlAndPlans("POST income-simulations", () -> call("POST", "/api/v1/me/income-simulations", sal, u.token()), 200);
        payloadSize(u);
        timeIt("GET forecast ANALYTICS", warm, reps, () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        timeIt("GET runway ANALYTICS", warm, reps, () -> call("GET", "/api/v1/me/runway", null, u.token()), 200);
        timeIt("POST runway/simulations", warm, reps,
                () -> call("POST", "/api/v1/me/runway/simulations", sim, u.token()), 200);
        timeIt("POST income-simulations", warm, reps,
                () -> call("POST", "/api/v1/me/income-simulations", sal, u.token()), 200);

        // ---- 폴백 경로 (서킷 OPEN → HTTP 없이 스냅샷/단순 평균) SQL·계획·시간
        fallbackPaths(u, warm, reps);

        // ---- 알림
        alertSection(u, o, empty, 100);

        if (full) {
            concurrency(u, o, others);
            faults(u);
        }
    }

    // ================================================================== 데이터 (결정적 규칙)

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

    /** 프로필(기준일 2019-10-15)·수집 기간(07-01~09-30)·거래 n건 (k = g % 100 분포, 2019-01-01 ~ 2019-10-14) */
    private void seedUser(long user, int n, String tag) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 10000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 100000)""", user);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'perf.csv', ?, 'perf.csv', 'COMPLETED', DATE '2019-07-01', DATE '2019-09-30', 1345)""",
                user, md5hex("imp-" + tag) + md5hex("imp2-" + tag));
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
        // 스냅샷: 대상 월(2019-10)·직전 월(2019-09), 버전 0 (현재 버전 이하), 1시간 전 생성 (35일 이내)
        for (String[] m : new String[][] {{"2019-10-01", "2019-10-15"}, {"2019-09-01", "2019-09-30"}}) {
            jdbcTemplate.update("""
                    INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                        profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                        anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                        long_term_monthly_expense, coverage_ratio)
                    VALUES (?, ?, ?, 0, 0, 0, 250000, 30000.00, 1180000, '[{"name":"bills","amount":250000,"billing_day":5}]'::jsonb,
                        900000, 3, 92, FALSE, 'rules-v4.1', now() - interval '1 hour', 1163125, 1.00)""",
                    user, LocalDate.parse(m[0]), LocalDate.parse(m[1]));
        }
    }

    /**
     * 알림 n건: 홀수 i는 이상 지출(사용자 거래에 연결, writer와 같은 payload 형식), 짝수 i는 예산 초과(거래 없음).
     * created_at = 기준 + (i / 3) × 7µs → 3건씩 같은 마이크로초, 묶음끼리는 다른 마이크로초(대부분 같은 초).
     * 읽음 비율 80%(i % 5 <> 0): 대부분 읽힌 상태에서 unreadOnly가 부분 인덱스를 쓰는지 보려는 선택.
     */
    private void seedAlerts(long user, int n, String tag) {
        jdbcTemplate.update("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, is_read, created_at)
                SELECT ?, t.id, 'ANOMALY_DETECTED', t.transacted_on,
                       '이상 지출이 감지되었습니다: ' || t.category || ' ' || to_char(t.amount_krw, 'FM999,999,999,999') || '원',
                       jsonb_build_object('transaction_id', t.id, 'transacted_on', t.transacted_on::text, 'category', t.category,
                           'amount_krw', t.amount_krw, 'anomaly_score', '3.100'),
                       (x.i % 5) <> 0, TIMESTAMPTZ '2026-11-01 00:00:00+00' + ((x.i / 3) * 7) * INTERVAL '1 microsecond'
                  FROM (SELECT id, row_number() OVER (ORDER BY id) AS rn FROM transactions WHERE user_id = ?) r
                  JOIN transactions t ON t.id = r.id
                  CROSS JOIN LATERAL (SELECT (r.rn * 2 - 1)::bigint AS i) x
                 WHERE r.rn <= ?""", user, user, n / 2);
        jdbcTemplate.update("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, is_read, created_at)
                SELECT ?, NULL, 'DAILY_BUDGET_EXCEEDED', DATE '2000-01-01' + g::int,
                       '일일 예산을 초과했습니다: ' || (DATE '2000-01-01' + g::int) || ' 지출 152,000원, 예산 120,000원',
                       '{"spent":152000,"budget":120000,"over":32000}'::jsonb,
                       ((g * 2) % 5) <> 0, TIMESTAMPTZ '2026-11-01 00:00:00+00' + (((g * 2) / 3) * 7) * INTERVAL '1 microsecond'
                  FROM generate_series(1, ?) g""", user, n / 2);
    }

    /** 정상 생성 경로(writer)로도 2건 만든다 */
    private void writerAlerts(long user) {
        Long tx = jdbcTemplate.queryForObject("""
                SELECT max(t.id) FROM transactions t WHERE t.user_id = ?
                   AND NOT EXISTS (SELECT 1 FROM alerts a WHERE a.transaction_id = t.id)""", Long.class, user);
        anomalyWriter.insert(new AnomalyAlertWriter.Alert(user, tx, LocalDate.parse("2019-09-22"), "Restaurants", 176_330,
                new java.math.BigDecimal("5.746")), java.time.Instant.parse("2026-11-30T00:00:00Z"));
        budgetWriter.insert(user, LocalDate.parse("1990-01-01"), 152_000, 120_000, java.time.Instant.parse("2026-11-30T00:00:01Z"));
    }

    /**
     * 다른 사용자 backlog: 사용자 200명(직접 INSERT, 로그인 안 함), PUBLISHED 100,000, PENDING 20,000(절반 미래 재시도), PROCESSING 50,
     * DEAD 5,000(분류·예측 반반), 복구 행 1,000(WAITING 300·COMPLETED 500·MANUAL 200), 스냅샷 200명 × 24개월.
     * 측정 사용자 U: PUBLISHED 1,000, 연결된 DEAD 5 + COMPLETED 복구 5 (UNRESOLVED 아님).
     */
    private void seedBacklog(long u, long o) {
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

    private void statsAndAnalyze() {
        List<String> tables = List.of("users", "financial_profiles", "import_batches", "transactions", "alerts",
                "monthly_pattern_snapshots", "outbox_events", "outbox_recoveries");
        for (String t : tables) {
            line("stats before ANALYZE %s: %s", t, jdbcTemplate.queryForMap("SELECT last_analyze, last_autoanalyze, n_live_tup, "
                    + "n_mod_since_analyze FROM pg_stat_user_tables WHERE relname = ?", t));
        }
        long s = System.nanoTime();
        for (String t : tables) {
            jdbcTemplate.execute("ANALYZE " + t);
        }
        line("ANALYZE %d tables (test DB only): %.0f ms. EXPLAIN below runs after this ANALYZE.", tables.size(),
                (System.nanoTime() - s) / 1e6);
    }

    private void rowCounts(long u, long o) {
        for (String t : List.of("users", "financial_profiles", "import_batches", "transactions", "alerts",
                "monthly_pattern_snapshots", "outbox_events", "outbox_recoveries")) {
            line("rows %s total=%,d", t, jdbcTemplate.queryForObject("SELECT count(*) FROM " + t, Long.class));
        }
        line("transactions U=%,d O=%,d", count("SELECT count(*) FROM transactions WHERE user_id = ?", u),
                count("SELECT count(*) FROM transactions WHERE user_id = ?", o));
        line("transactions U by kind: %s", jdbcTemplate.queryForList("""
                SELECT tx_type, coalesce(expense_type, '-') AS et, source, deleted_at IS NOT NULL AS deleted, is_anomaly, count(*)
                  FROM transactions WHERE user_id = ? GROUP BY 1, 2, 3, 4, 5 ORDER BY 1, 2, 3, 4, 5""", u));
        line("transactions U in basis 2019-07-01..09-30=%,d, eligible in basis (forecast input)=%,d",
                count("SELECT count(*) FROM transactions WHERE user_id = ? AND transacted_on BETWEEN DATE '2019-07-01' "
                        + "AND DATE '2019-09-30'", u),
                count("SELECT count(*) FROM transactions t WHERE t.user_id = ? AND " + ForecastInputReader.ELIGIBLE
                        + " AND t.transacted_on BETWEEN DATE '2019-07-01' AND DATE '2019-09-30'", u));
        line("alerts U=%,d (unread %,d, anomaly %,d, budget %,d, distinct created_at %,d) O=%,d",
                count("SELECT count(*) FROM alerts WHERE user_id = ?", u),
                count("SELECT count(*) FROM alerts WHERE user_id = ? AND NOT is_read", u),
                count("SELECT count(*) FROM alerts WHERE user_id = ? AND alert_type = 'ANOMALY_DETECTED'", u),
                count("SELECT count(*) FROM alerts WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED'", u),
                count("SELECT count(DISTINCT created_at) FROM alerts WHERE user_id = ?", u),
                count("SELECT count(*) FROM alerts WHERE user_id = ?", o));
        line("outbox by status: %s", jdbcTemplate.queryForList(
                "SELECT status, count(*), count(*) FILTER (WHERE user_id = " + u + ") AS u FROM outbox_events GROUP BY 1 ORDER BY 1"));
        line("recoveries by status: %s", jdbcTemplate.queryForList(
                "SELECT status, count(*) FROM outbox_recoveries GROUP BY 1 ORDER BY 1"));
    }

    private long count(String sql, long user) {
        return jdbcTemplate.queryForObject(sql, Long.class, user);
    }

    // ================================================================== SQL 수·실행 계획

    /** 한 번 호출해 실행된 SQL·트랜잭션 제어를 세고, 실행된 SQL마다 같은 파라미터로 EXPLAIN (ANALYZE, BUFFERS) */
    private List<P6SqlRecorder.Event> sqlAndPlans(String label, Supplier<HttpRes> call, int expect) throws SQLException {
        List<P6SqlRecorder.Event> ev = capture(label, call, expect);
        explainAll(label, ev);
        return ev;
    }

    private List<P6SqlRecorder.Event> capture(String label, Supplier<HttpRes> call, int expect) {
        int before = FAKE.calls.get();
        P6SqlRecorder.start();
        HttpRes r = call.get();
        List<P6SqlRecorder.Event> ev = new ArrayList<>();
        for (P6SqlRecorder.Event e : P6SqlRecorder.stop()) {
            if (!e.thread().startsWith("qtp") && !e.thread().equals(Thread.currentThread().getName())) {
                ev.add(e);
            }
        }
        FAKE.requests.clear();
        long sql = ev.stream().filter(e -> e.kind() == P6SqlRecorder.Kind.EXECUTE).count();
        line("\n[SQL] %s -> HTTP %d (expected %d), business SQL statements=%d, analytics HTTP=%d, threads=%s", label,
                r.status(), expect, sql, FAKE.calls.get() - before,
                new LinkedHashSet<>(ev.stream().map(P6SqlRecorder.Event::thread).toList()));
        P6SqlRecorder.summarize(ev).forEach((k, v) -> line("    %3d x %s", v, k));
        return ev;
    }

    private void explainAll(String label, List<P6SqlRecorder.Event> ev) throws SQLException {
        Set<String> seen = new LinkedHashSet<>();
        for (P6SqlRecorder.Event e : ev) {
            if (e.kind() != P6SqlRecorder.Kind.EXECUTE) {
                continue;
            }
            String key = e.sql() + e.params().stream().map(p -> Arrays.toString(p.args())).toList();
            if (seen.add(key)) {
                explain(label, e);
            }
        }
    }

    private void explain(String label, P6SqlRecorder.Event e) throws SQLException {
        String head = e.sql().replaceAll("\\s+", " ").trim();
        boolean write = head.toUpperCase().startsWith("UPDATE") || head.toUpperCase().startsWith("INSERT")
                || head.toUpperCase().startsWith("DELETE");
        plans.append("\n----- ").append(label).append('\n').append("SQL: ").append(head).append('\n').append("params: ")
                .append(e.params().stream().map(p -> Arrays.toString(Arrays.copyOfRange(p.args(), 1, p.args().length)))
                        .toList()).append('\n');
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            c.setAutoCommit(false);
            try (PreparedStatement ps = P6SqlRecorder.replay(c, "EXPLAIN (ANALYZE, BUFFERS) ", e);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    plans.append(rs.getString(1)).append('\n');
                }
            } finally {
                c.rollback();   // UPDATE의 EXPLAIN ANALYZE는 실제로 실행되므로 되돌린다 (SELECT도 같은 방식)
                c.setAutoCommit(true);
            }
        }
        if (write) {
            plans.append("(rolled back)\n");
        }
    }

    private void explainSql(String label, String sql, Object... args) throws SQLException {
        plans.append("\n----- ").append(label).append('\n').append("SQL: ").append(sql.replaceAll("\\s+", " ").trim())
                .append('\n').append("params: ").append(Arrays.toString(args)).append('\n');
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        plans.append(rs.getString(1)).append('\n');
                    }
                }
            } finally {
                c.rollback();
                c.setAutoCommit(true);
            }
        }
        plans.append("(executed inside a transaction, rolled back)\n");
    }

    // ================================================================== 시간 측정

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
        long cpu0 = processCpu();
        long[] ns = new long[reps];
        int ok = 0;
        Map<Integer, Integer> statuses = new LinkedHashMap<>();
        long s = System.nanoTime();
        for (int i = 0; i < reps; i++) {
            HttpRes r = call.get();
            FAKE.requests.clear();
            ns[i] = r.nanos();
            statuses.merge(r.status(), 1, Integer::sum);
            if (r.status() == expect) {
                ok++;
            }
        }
        long wall = System.nanoTime() - s;
        line("[TIME] %-44s n=%d ok=%d statuses=%s %s analyticsHTTP=%d wall=%.2fs jvmCpu=%.0f%% heapUsed=%dMB", label, reps,
                ok, statuses, pct(ns), FAKE.calls.get() - http0, wall / 1e9, cpuPct(cpu0, wall), heapMb());
    }

    private static String pct(long[] ns) {
        long[] s = ns.clone();
        Arrays.sort(s);
        return String.format("min=%.1f p50=%.1f p95=%.1f p99=%.1f max=%.1f ms", s[0] / 1e6, s[idx(s, 0.50)] / 1e6,
                s[idx(s, 0.95)] / 1e6, s[idx(s, 0.99)] / 1e6, s[s.length - 1] / 1e6);
    }

    private static int idx(long[] s, double q) {
        return Math.min(s.length - 1, (int) Math.ceil(q * s.length) - 1);
    }

    private static long processCpu() {
        return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
    }

    private static double cpuPct(long cpu0, long wall) {
        return 100.0 * (processCpu() - cpu0) / wall / Runtime.getRuntime().availableProcessors();
    }

    private static long heapMb() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
    }

    private void payloadSize(Login u) {
        FAKE.requests.clear();
        call("GET", "/api/v1/me/forecast", null, u.token());
        if (!FAKE.requests.isEmpty()) {
            String body = FAKE.requests.getFirst().toString();
            line("forecast request to analytics: transactions=%,d jsonBytes≈%,d (re-serialized by the fake)",
                    FAKE.requests.getFirst().get("transactions").size(), body.getBytes(StandardCharsets.UTF_8).length);
        }
        FAKE.requests.clear();
    }

    private void resetFake() {
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        analyticsClient.circuitBreaker().reset();
    }

    // ================================================================== 폴백

    private void fallbackPaths(Login u, int warm, int reps) throws SQLException {
        resetFake();
        analyticsClient.circuitBreaker().transitionToOpenState();
        line("\n-- fallback paths with circuit OPEN (no analytics HTTP); CB state=%s", analyticsClient.circuitBreaker().getState());
        sqlAndPlans("GET forecast SNAPSHOT same month (CB open)", () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        timeIt("GET forecast SNAPSHOT same month (CB open)", warm, reps,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ? AND target_month = DATE '2019-10-01'",
                u.id());
        sqlAndPlans("GET forecast SNAPSHOT previous month (CB open)", () -> call("GET", "/api/v1/me/forecast", null, u.token()),
                200);
        timeIt("GET forecast SNAPSHOT previous month (CB open)", warm, reps,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        jdbcTemplate.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ?", u.id());
        sqlAndPlans("GET forecast SIMPLE_AVERAGE (CB open)", () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        timeIt("GET forecast SIMPLE_AVERAGE (CB open)", warm, reps,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 200);
        timeIt("GET runway SIMPLE_AVERAGE (CB open)", warm, reps,
                () -> call("GET", "/api/v1/me/runway", null, u.token()), 200);
        line("CB state after fallback block=%s", analyticsClient.circuitBreaker().getState());
        // 분석 대기 503
        jdbcTemplate.update("INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, "
                + "status) VALUES (md5('u-pending')::uuid, 'TRANSACTION', 1, ?, 'ClassificationRequested', "
                + "'{\"trigger\":\"MANUAL_CREATED\"}', 'PENDING')", u.id());
        resetFake();
        sqlAndPlans("GET forecast 503 ANALYSIS_IN_PROGRESS", () -> call("GET", "/api/v1/me/forecast", null, u.token()), 503);
        timeIt("GET forecast 503 ANALYSIS_IN_PROGRESS", warm, reps,
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 503);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = md5('u-pending')::uuid");
        // 데이터 변경 409: 가짜 예측기가 응답 직전에 ledger_version을 올린다(fixture 쓰기, 측정 SQL 수에서 제외)
        FAKE.beforeRespond = n -> jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?",
                u.id());
        capture("GET forecast 409 DATA_CHANGED", () -> call("GET", "/api/v1/me/forecast", null, u.token()), 409);
        timeIt("GET forecast 409 DATA_CHANGED", 2, Math.min(reps, 30),
                () -> call("GET", "/api/v1/me/forecast", null, u.token()), 409);
        FAKE.beforeRespond = n -> { };
        // 스냅샷 복구 (다음 단계용)
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                VALUES (?, DATE '2019-10-01', DATE '2019-10-15', 0, 0, 0, 250000, 30000.00, 1180000, '[]'::jsonb,
                    900000, 3, 92, FALSE, 'rules-v4.1', now() - interval '1 hour', 1163125, 1.00)""", u.id());
        resetFake();
    }

    // ================================================================== 알림

    private void alertSection(Login u, Login o, Login empty, int reps) throws SQLException {
        line("\n-- alerts");
        String base = "/api/v1/me/alerts";
        for (int limit : new int[] {1, 50, 100}) {
            sqlAndPlans("GET alerts first page limit=" + limit, () -> call("GET", base + "?limit=" + limit, null, u.token()), 200);
        }
        sqlAndPlans("GET alerts unreadOnly first page limit=50",
                () -> call("GET", base + "?unreadOnly=true&limit=50", null, u.token()), 200);
        // 커서 위치: 중간(전체의 약 절반)·깊은(마지막 페이지)
        List<String> cursors = walkCursors(u, base + "?limit=100");
        List<String> unreadCursors = walkCursors(u, base + "?unreadOnly=true&limit=100");
        line("pages limit=100 all=%d unreadOnly=%d", cursors.size() + 1, unreadCursors.size() + 1);
        String mid = cursors.get(cursors.size() / 2);
        String deep = cursors.getLast();
        String uMid = unreadCursors.isEmpty() ? null : unreadCursors.get(unreadCursors.size() / 2);
        String uDeep = unreadCursors.isEmpty() ? null : unreadCursors.getLast();
        sqlAndPlans("GET alerts cursor middle limit=50", () -> call("GET", base + "?limit=50&cursor=" + mid, null, u.token()), 200);
        sqlAndPlans("GET alerts cursor deep limit=50", () -> call("GET", base + "?limit=50&cursor=" + deep, null, u.token()), 200);
        if (uMid != null) {
            sqlAndPlans("GET alerts unreadOnly cursor middle limit=50",
                    () -> call("GET", base + "?unreadOnly=true&limit=50&cursor=" + uMid, null, u.token()), 200);
            sqlAndPlans("GET alerts unreadOnly cursor deep limit=50",
                    () -> call("GET", base + "?unreadOnly=true&limit=50&cursor=" + uDeep, null, u.token()), 200);
        }
        sqlAndPlans("GET alerts no result (user without alerts, others have many)",
                () -> call("GET", base + "?limit=50", null, empty.token()), 200);
        timeIt("GET alerts first page limit=50", 20, reps, () -> call("GET", base + "?limit=50", null, u.token()), 200);
        timeIt("GET alerts first page limit=100", 20, reps, () -> call("GET", base + "?limit=100", null, u.token()), 200);
        timeIt("GET alerts first page limit=1", 20, reps, () -> call("GET", base + "?limit=1", null, u.token()), 200);
        timeIt("GET alerts cursor deep limit=50", 20, reps,
                () -> call("GET", base + "?limit=50&cursor=" + deep, null, u.token()), 200);
        timeIt("GET alerts unreadOnly first page limit=50", 20, reps,
                () -> call("GET", base + "?unreadOnly=true&limit=50", null, u.token()), 200);
        if (uDeep != null) {
            timeIt("GET alerts unreadOnly cursor deep limit=50", 20, reps,
                    () -> call("GET", base + "?unreadOnly=true&limit=50&cursor=" + uDeep, null, u.token()), 200);
        }
        timeIt("GET alerts no result", 20, reps, () -> call("GET", base + "?limit=50", null, empty.token()), 200);

        // 읽음: 읽지 않은 알림·이미 읽은 알림·없는 알림·다른 사용자 알림
        List<Long> unread = jdbcTemplate.queryForList(
                "SELECT id FROM alerts WHERE user_id = ? AND NOT is_read ORDER BY id LIMIT ?", Long.class, u.id(), reps + 1);
        long read = jdbcTemplate.queryForObject("SELECT min(id) FROM alerts WHERE user_id = ? AND is_read", Long.class, u.id());
        long otherAlert = jdbcTemplate.queryForObject("SELECT min(id) FROM alerts WHERE user_id = ?", Long.class, o.id());
        String upd = "UPDATE alerts SET is_read = TRUE WHERE id = ? AND user_id = ?";
        explainSql("PATCH read UPDATE unread owned", upd, unread.getLast(), u.id());
        explainSql("PATCH read UPDATE already read", upd, read, u.id());
        explainSql("PATCH read UPDATE nonexistent", upd, 999_999_999L, u.id());
        explainSql("PATCH read UPDATE other user's alert", upd, otherAlert, u.id());
        capture("PATCH read unread", () -> call("PATCH", base + "/" + unread.getLast() + "/read", null, u.token()), 204);
        Map<String, Object> v0 = jdbcTemplate.queryForMap("SELECT ctid::text, xmin::text FROM alerts WHERE id = ?", read);
        capture("PATCH read already read", () -> call("PATCH", base + "/" + read + "/read", null, u.token()), 204);
        Map<String, Object> v1 = jdbcTemplate.queryForMap("SELECT ctid::text, xmin::text FROM alerts WHERE id = ?", read);
        line("already-read row version before=%s after=%s (a new tuple version is written even when the value is the same)",
                v0, v1);
        capture("PATCH read nonexistent", () -> call("PATCH", base + "/999999999/read", null, u.token()), 404);
        capture("PATCH read other user's", () -> call("PATCH", base + "/" + otherAlert + "/read", null, u.token()), 404);
        AtomicInteger next = new AtomicInteger();
        timeIt("PATCH read unread (distinct alerts)", 0, reps,
                () -> call("PATCH", base + "/" + unread.get(next.getAndIncrement()) + "/read", null, u.token()), 204);
        timeIt("PATCH read already read (same alert)", 20, reps,
                () -> call("PATCH", base + "/" + read + "/read", null, u.token()), 204);
        timeIt("PATCH read nonexistent", 20, reps, () -> call("PATCH", base + "/999999999/read", null, u.token()), 404);
    }

    private List<String> walkCursors(Login u, String first) {
        List<String> cursors = new ArrayList<>();
        String cursor = null;
        for (int i = 0; i < 10_000; i++) {
            HttpRes r = call("GET", first + (cursor == null ? "" : "&cursor=" + cursor), null, u.token());
            var b = JSON.readTree(r.body());
            if (!b.get("hasNext").asBoolean()) {
                return cursors;
            }
            cursor = b.get("nextCursor").asString();
            cursors.add(cursor);
        }
        throw new IllegalStateException("too many pages");
    }

    // ================================================================== 동시 요청

    private record Conc(long[] ns, Map<Integer, Integer> statuses, long wall, int maxActive, int maxWaiting, int http) {
    }

    private Conc concurrent(int threads, int perThread, IntFunction<HttpRes> task) throws Exception {
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        AtomicBoolean sampling = new AtomicBoolean(true);
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger maxWaiting = new AtomicInteger();
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                maxWaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        sampler.start();
        int http0 = FAKE.calls.get();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<HttpRes>>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int tid = t;
            fs.add(ex.submit(() -> {
                go.await();
                List<HttpRes> rs = new ArrayList<>();
                for (int i = 0; i < perThread; i++) {
                    rs.add(task.apply(tid));
                    FAKE.requests.clear();
                }
                return rs;
            }));
        }
        long s = System.nanoTime();
        go.countDown();
        List<HttpRes> all = new ArrayList<>();
        for (Future<List<HttpRes>> f : fs) {
            all.addAll(f.get(30, TimeUnit.MINUTES));
        }
        long wall = System.nanoTime() - s;
        ex.shutdownNow();
        sampling.set(false);
        sampler.join();
        Map<Integer, Integer> st = new LinkedHashMap<>();
        all.forEach(r -> st.merge(r.status(), 1, Integer::sum));
        return new Conc(all.stream().mapToLong(HttpRes::nanos).toArray(), st, wall, maxActive.get(), maxWaiting.get(),
                FAKE.calls.get() - http0);
    }

    private void concLine(String label, int threads, Conc c) {
        line("[CONC] %-40s c=%2d n=%d statuses=%s %s wall=%.2fs analyticsHTTP=%d hikariMaxActive=%d maxWaiting=%d",
                label, threads, c.ns().length, c.statuses(), pct(c.ns()), c.wall() / 1e9, c.http(), c.maxActive(),
                c.maxWaiting());
    }

    private void concurrency(Login u, Login o, List<Login> others) throws Exception {
        line("\n-- concurrency (local PC; levels 1/5/10: pool size 10 is the upper bound worth testing)");
        resetFake();
        for (int c : new int[] {1, 5, 10}) {
            concLine("same user GET forecast", c, concurrent(c, 20, t -> call("GET", "/api/v1/me/forecast", null, u.token())));
        }
        for (int c : new int[] {1, 5, 10}) {
            concLine("different users GET forecast", c,
                    concurrent(c, 20, t -> call("GET", "/api/v1/me/forecast", null, others.get(t).token())));
        }
        // 다른 사용자 응답이 섞이지 않는지: 사용자별 응답 본문이 단독 호출과 같은가 (computedAt 제외)
        Map<Integer, String> solo = new LinkedHashMap<>();
        for (int i = 0; i < 10; i++) {
            solo.put(i, stripComputed(call("GET", "/api/v1/me/forecast", null, others.get(i).token()).body()));
        }
        AtomicInteger mismatch = new AtomicInteger();
        concurrent(10, 5, t -> {
            HttpRes r = call("GET", "/api/v1/me/forecast", null, others.get(t).token());
            if (!stripComputed(r.body()).equals(solo.get(t))) {
                mismatch.incrementAndGet();
            }
            return r;
        });
        line("different users concurrent responses identical to solo responses: mismatches=%d of 50", mismatch.get());
        String sal = "{\"requestedMonthlyIncome\":3500000}";
        for (int c : new int[] {3, 9}) {
            concLine("same user forecast+runway+salary mixed", c, concurrent(c, 20, t -> switch (t % 3) {
                case 0 -> call("GET", "/api/v1/me/forecast", null, u.token());
                case 1 -> call("GET", "/api/v1/me/runway", null, u.token());
                default -> call("POST", "/api/v1/me/income-simulations", sal, u.token());
            }));
        }
        List<Long> unread = jdbcTemplate.queryForList(
                "SELECT id FROM alerts WHERE user_id = ? AND NOT is_read ORDER BY id DESC LIMIT 100", Long.class, u.id());
        AtomicInteger k = new AtomicInteger();
        concLine("alerts list + read mixed", 10, concurrent(10, 20, t -> t % 2 == 0
                ? call("GET", "/api/v1/me/alerts?limit=50", null, u.token())
                : call("PATCH", "/api/v1/me/alerts/" + unread.get(k.getAndIncrement() % unread.size()) + "/read", null,
                        u.token())));
        // HTTP 수신 중 DB 세션 상태 (ForecastProvider는 트랜잭션 밖에서 HTTP)
        List<Integer> idle = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Integer> active = new java.util.concurrent.CopyOnWriteArrayList<>();
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        FAKE.beforeRespond = n -> {
            active.add(pool.getActiveConnections());
            idle.add(jdbcTemplate.queryForObject("""
                    SELECT count(*)::int FROM pg_stat_activity
                     WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()
                       AND state LIKE 'idle in transaction%'""", Integer.class));
        };
        concurrent(5, 4, t -> call("GET", "/api/v1/me/forecast", null, u.token()));
        FAKE.beforeRespond = n -> { };
        line("during analytics HTTP (5 concurrent same-user forecasts, 20 samples): idle-in-transaction sessions max=%d, "
                + "hikari active (incl. the sampling query's own connection) max=%d", idle.stream().mapToInt(i -> i).max().orElse(-1),
                active.stream().mapToInt(i -> i).max().orElse(-1));
    }

    private static String stripComputed(String body) {
        return body.replaceAll("\"computedAt\":\"[^\"]*\"", "");
    }

    // ================================================================== 장애

    private void faults(Login u) throws Exception {
        line("\n-- faults (WireMock; production retry/CB/timeout settings)");
        String f = "/api/v1/me/forecast";
        resetFake();
        line("initial CB=%s", analyticsClient.circuitBreaker().getState());
        FAKE.statusOverride = 500;
        FAKE.errorCode = "INTERNAL_ERROR";
        for (int i = 1; i <= 12; i++) {
            int http0 = FAKE.calls.get();
            HttpRes r = call("GET", f, null, u.token());
            var cb = analyticsClient.circuitBreaker();
            line("  5xx req#%d status=%d %.0f ms source=%s analyticsHTTP=%d CB=%s failedCalls=%d bufferedCalls=%d", i, r.status(),
                    r.nanos() / 1e6, field(r.body(), "source"), FAKE.calls.get() - http0, cb.getState(),
                    cb.getMetrics().getNumberOfFailedCalls(), cb.getMetrics().getNumberOfBufferedCalls());
            FAKE.requests.clear();
        }
        timeIt("GET forecast while CB OPEN after 5xx (fallback)", 0, 50, () -> call("GET", f, null, u.token()), 200);
        resetFake();
        FAKE.beforeRespond = n -> {
            try {
                Thread.sleep(3_500);   // read timeout 3s를 넘김
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        for (int i = 1; i <= 3; i++) {
            int http0 = FAKE.calls.get();
            HttpRes r = call("GET", f, null, u.token());
            line("  timeout req#%d status=%d %.0f ms source=%s analyticsHTTP=%d CB=%s", i, r.status(), r.nanos() / 1e6,
                    field(r.body(), "source"), FAKE.calls.get() - http0, analyticsClient.circuitBreaker().getState());
        }
        FAKE.beforeRespond = n -> { };
        Thread.sleep(4_000);   // 잠든 WireMock 스레드가 끝나길 기다림
        resetFake();
        timeIt("GET forecast after CB reset (normal again)", 5, 30, () -> call("GET", f, null, u.token()), 200);
    }

    private static String field(String body, String name) {
        try {
            var n = JSON.readTree(body).get(name);
            return n == null ? "-" : n.asString();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    // ================================================================== 정리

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

    private static String md5hex(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void line(String fmt, Object... args) {
        String s = args.length == 0 ? fmt : String.format(fmt, args);
        out.append(s).append('\n');
        System.out.println("[P6-6] " + s);
    }
}
