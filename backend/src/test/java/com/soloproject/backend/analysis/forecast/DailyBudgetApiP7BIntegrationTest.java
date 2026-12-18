package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.runway.RunwayProfile;
import com.soloproject.backend.runway.RunwayProfileReader;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * P7-B S3 {@code GET /api/v1/me/budget/daily} — 실제 HTTP(JWT·필터) + 테스트 전용 DB + WireMock 가짜 예측기(런웨이 통합 테스트와 같은 방식).
 * 같은 데이터로 실제 예측 단계(Outbox Relay)를 돌려 만든 예산 초과 알림과 API의 예산·초과 날짜가 같은지 확인한다(SPEC §3.F).
 * 예산 기대값은 손 계산이다: 월급 3,100,000 ÷ 10월 31일 = 100,000 (고정비 0, 목표 저축 0).
 */
@Import({MutableClock.Config.class, DailyBudgetApiP7BIntegrationTest.HookConfig.class})
class DailyBudgetApiP7BIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/budget/daily";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");   // KST 2026-11-26
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    private static final List<String> FIELDS = List.of("analysisDate", "today", "targetMonth", "dailyBudget", "budgetBasis",
            "days", "staleBalance", "forecast");

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE));
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + UUID.randomUUID());
        registry.add("app.analytics.retry.wait-duration", () -> "10ms");
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop();
    }

    /** 실제 프로필 읽기 직전(= 예측 반환 뒤)에 테스트가 DB를 바꾸는 훅 (테스트 전용 @Primary 빈, 운영 코드 분기 없음) */
    static final class HookedProfileReader extends RunwayProfileReader {
        volatile LongConsumer beforeRead = u -> { };

        HookedProfileReader(JdbcTemplate jdbc, PlatformTransactionManager tm) {
            super(jdbc, tm);
        }

        @Override
        public Optional<RunwayProfile> read(long userId) {
            beforeRead.accept(userId);
            return super.read(userId);
        }
    }

    @TestConfiguration
    static class HookConfig {
        @Bean
        @Primary
        HookedProfileReader budgetHookedProfileReader(JdbcTemplate jdbc, PlatformTransactionManager tm) {
            return new HookedProfileReader(jdbc, tm);
        }
    }

    @Autowired private MutableClock clock;
    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private HookedProfileReader hooked;
    @Autowired private OutboxRepository repository;
    @Autowired private OutboxEventRecorder recorder;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ForecastInputReader forecastReader;
    @Autowired private ForecastWriter writer;
    @Autowired private PendingAnalysis pending;
    @Autowired private JsonMapper jsonMapper;

    @BeforeEach
    void reset() {
        clock.set(T0);
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        hooked.beforeRead = u -> { };
        analyticsClient.circuitBreaker().reset();
    }

    // ------------------------------------------------------------------ data (가짜 fixture만)

    private record Login(long userId, String token) {
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        return new Login(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email), token);
    }

    private void profile(long u, long pay, long savings) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, DATE '2019-10-03', 'MONTHLY', ?, 25, ?)""", u, pay, savings);
    }

    private void coverage(long u) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-07-01', DATE '2019-10-03', 1345)""",
                u, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    private void row(long u, String date, long amount, String type, boolean anomaly) {
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, is_anomaly, anomaly_reason, anomaly_score,
                    row_fingerprint)
                VALUES (?, 'CSV', ?, 'Food', 'food', ?, 'EXPENSE', 'Restaurants', ?, ?, ?, ?, ?, ?)""", u,
                LocalDate.parse(date), amount, type, "UNCLASSIFIED".equals(type) ? null : "DEFAULT", anomaly,
                anomaly ? "Z_SCORE" : null, anomaly ? new java.math.BigDecimal("3.000") : null,
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 기준일 2019-10-03, 7일 범위 [09-27, 10-03] */
    private Login budgetUser(String email, long savings) {
        Login l = login(email);
        profile(l.userId(), 3_100_000, savings);
        coverage(l.userId());
        row(l.userId(), "2019-09-26", 200_000, "VARIABLE", false);        // 범위 전날: 나오지 않음
        row(l.userId(), "2019-09-27", 60_000, "VARIABLE", false);
        row(l.userId(), "2019-09-27", 40_001, "VARIABLE", false);         // 같은 날 합 100,001 → 초과
        row(l.userId(), "2019-09-28", 100_000, "VARIABLE", false);        // 예산과 같음 → 초과 아님
        row(l.userId(), "2019-10-01", 150_000, "VARIABLE", true);         // 이상 지출도 변동비 합계에 포함(알림과 같음)
        row(l.userId(), "2019-10-02", 500_000, "UNCLASSIFIED", false);    // 미분류: 변동비 아님
        return l;
    }

    private Res budget(Login l) {
        return get(PATH, "Authorization", bearer(l.token()));
    }

    private static JsonNode ok(Res res) {
        assertThat(res.status()).as(res.body()).isEqualTo(200);
        JsonNode b = res.json();
        assertThat(b.propertyNames()).containsExactlyInAnyOrderElementsOf(FIELDS);
        assertThat(b.get("days")).hasSize(7);
        return b;
    }

    private static void error(Res res, int status, String code) {
        assertThat(res.status()).as(res.body()).isEqualTo(status);
        assertThat(res.json().get("code").asString()).isEqualTo(code);
        assertThat(res.body()).doesNotContain("Exception", "at com.", "SELECT", "fake-token");
    }

    private static List<String> days(JsonNode b) {
        List<String> out = new ArrayList<>();
        b.get("days").forEach(d -> out.add(d.get("date").asString() + " " + d.get("variableSpent").asLong() + " "
                + (d.get("remaining").isNull() ? "null" : d.get("remaining").asLong()) + " "
                + (d.get("exceeded").isNull() ? "null" : d.get("exceeded").asBoolean())));
        return out;
    }

    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "outbox_recoveries", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    /** 실제 예측 단계 1회 (프로필 변경 이벤트 → 스냅샷·예산 초과 알림) */
    private void runForecastStage(long u) {
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, u);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> recorder.record(u, "TRANSACTION", u,
                OutboxEventType.ForecastRequested, Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
        OutboxProperties props = OutboxProperties.defaults();
        new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 1234), props,
                List.of(new ForecastStageHandler(forecastReader, writer, pending, analyticsClient,
                        new ForecastConfig.Limits(20000, 8_000_000), jsonMapper)), transactionManager).runOnce();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void budgetAndSevenDaysMatchHandComputedValuesAndTheBudgetAlerts() {
        Login l = budgetUser("p7b-budget@example.com", 0);
        String before = dump();
        JsonNode b = ok(budget(l));
        assertThat(dump()).isEqualTo(before);                                       // 조회는 DB·버전·Outbox를 바꾸지 않는다
        assertThat(b.get("analysisDate").asString()).isEqualTo("2019-10-03");
        assertThat(b.get("today").asString()).isEqualTo("2026-11-26");              // 기준일 ≠ 오늘: "오늘의 예산"이 아님
        assertThat(b.get("targetMonth").asString()).isEqualTo("2019-10");
        assertThat(b.get("dailyBudget").asLong()).isEqualTo(100_000);
        assertThat(b.get("budgetBasis").asString()).isEqualTo("CONFIRMED");
        assertThat(b.get("staleBalance").asBoolean()).isTrue();
        assertThat(b.get("forecast").get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(days(b)).containsExactly(
                "2019-09-27 100001 -1 true",
                "2019-09-28 100000 0 false",
                "2019-09-29 0 100000 false",
                "2019-09-30 0 100000 false",
                "2019-10-01 150000 -50000 true",
                "2019-10-02 0 100000 false",
                "2019-10-03 0 100000 false");

        runForecastStage(l.userId());
        List<Map<String, Object>> alerts = jdbcTemplate.queryForList("""
                SELECT alert_date::text AS d, payload::text AS p FROM alerts
                 WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED' ORDER BY alert_date""", l.userId());
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27", "2019-10-01");   // API exceeded 날짜와 같음
        for (Map<String, Object> a : alerts) {
            assertThat(jsonMapper.readTree((String) a.get("p")).get("budget").asLong()).isEqualTo(100_000);
        }
        assertThat(days(ok(budget(l)))).containsExactlyElementsOf(days(b));         // 알림 생성 뒤에도 같은 값
    }

    @Test
    void zeroBudgetNeverExceedsAndRemainingMayBeNegative() {
        Login l = budgetUser("p7b-budget-zero@example.com", 3_100_000);             // 목표 저축 = 월급 → 예산 0
        JsonNode b = ok(budget(l));
        assertThat(b.get("dailyBudget").asLong()).isZero();
        assertThat(days(b).getFirst()).isEqualTo("2019-09-27 100001 -100001 false");
        b.get("days").forEach(d -> assertThat(d.get("exceeded").asBoolean()).isFalse());
        runForecastStage(l.userId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM alerts WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED'", Integer.class,
                l.userId())).isZero();                                               // 예산 초과 알림도 만들지 않는다
    }

    @Test
    void simpleAverageFallbackHasNoBudgetButStillShowsSpending() {
        Login l = budgetUser("p7b-budget-simple@example.com", 0);
        analyticsClient.circuitBreaker().transitionToOpenState();
        JsonNode b = ok(budget(l));
        assertThat(b.get("forecast").get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(b.get("dailyBudget").isNull()).isTrue();                          // 0으로 바꾸지 않는다
        assertThat(days(b).getFirst()).isEqualTo("2019-09-27 100001 null null");
    }

    @Test
    void existingPublicErrorsAreReused() {
        Login none = login("p7b-budget-none@example.com");
        error(budget(none), 422, "PROFILE_REQUIRED");

        Login thin = login("p7b-budget-thin@example.com");
        profile(thin.userId(), 3_100_000, 0);                                        // 수집 기간 없음 → 관측 0일
        error(budget(thin), 422, "INSUFFICIENT_TRANSACTION_DATA");

        Login p = budgetUser("p7b-budget-pending@example.com", 0);
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'PENDING')""",
                UUID.randomUUID(), p.userId());
        Res pendingRes = budget(p);
        error(pendingRes, 503, "ANALYSIS_IN_PROGRESS");
        assertThat(pendingRes.json().get("message").asString()).isEqualTo("거래 내역을 분석하고 있습니다.");   // 2026-12-18 P7-B 문구 확정
        assertThat(pendingRes.header("Retry-After")).isNull();
    }

    @Test
    void profileChangeAfterTheForecastIsDataChangedButLedgerChangeIsNot() {
        Login l = budgetUser("p7b-budget-race@example.com", 0);
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE financial_profiles SET version = version + 1, target_savings = 1 WHERE user_id = ?", u);
        error(budget(l), 409, "DATA_CHANGED");

        Login m = budgetUser("p7b-budget-race2@example.com", 0);
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE users SET ledger_version = ledger_version + 1, analysis_version = analysis_version + 1 WHERE id = ?",
                u);
        ok(budget(m));                                                               // 런웨이와 같은 정책(SPEC §3.0)
    }

    @Test
    void usersAreIsolatedAndAuthIsRequired() {
        Login a = budgetUser("p7b-budget-a@example.com", 0);
        Login b = budgetUser("p7b-budget-b@example.com", 0);
        row(b.userId(), "2019-09-29", 777_777, "VARIABLE", false);
        assertThat(days(ok(budget(a))).get(2)).isEqualTo("2019-09-29 0 100000 false");
        assertThat(days(ok(budget(b))).get(2)).isEqualTo("2019-09-29 777777 -677777 true");

        error(get(PATH), 401, "UNAUTHORIZED");
        String unverified = signupAndLogin("p7b-budget-unverified@example.com", "Passw0rd!demo");
        error(get(PATH, "Authorization", bearer(unverified)), 403, "EMAIL_NOT_VERIFIED");
    }
}
