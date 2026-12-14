package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.runway.RunwayProfile;
import com.soloproject.backend.runway.RunwayProfileReader;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;

/**
 * P6-3 {@code GET /api/v1/me/runway}·{@code POST /api/v1/me/runway/simulations} — 실제 HTTP(JWT·필터) + 테스트 전용 DB +
 * WireMock 가짜 예측기. 실제 {@code ForecastProvider}·{@code RunwayService}·계산기를 그대로 쓴다. 유일한 테스트 장치는
 * {@link HookedProfileReader}: 실제 프로필 읽기 <b>직전</b>(= Provider 반환 뒤)에 테스트가 DB를 바꾸는 훅을 넣고 그때의 Spring 트랜잭션
 * 상태를 기록한다(운영 코드에 테스트 분기 없음). 실제 FastAPI는 부르지 않는다.
 */
@Import({MutableClock.Config.class, RunwayApiIntegrationTest.HookConfig.class})
class RunwayApiIntegrationTest extends HttpApiTest {

    private static final String GET = "/api/v1/me/runway";
    private static final String SIM = "/api/v1/me/runway/simulations";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");   // KST 2026-11-26 12:00:00
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();

    private static final List<String> FIELDS = List.of("status", "monthlyIncome", "longTermMonthlyExpense", "netCashflow",
            "startDate", "depletionDate", "depletionMonth", "depletesBeyondHorizon", "shortageDate", "minBalance",
            "recoveryDate", "runwayDays", "runwayMonths", "monthlyBalances", "forecast", "staleBalance",
            "incomeBasis", "expectedMonthlyIncome", "expectedNetCashflow");   // X12 V7 추가
    private static final List<String> QUALITY = List.of("source", "fallbackReason", "degraded", "lowConfidence",
            "dailyAverageScope", "targetMonth", "resultTargetMonth", "snapshotMonth", "dataAsOfDate", "generatedAt",
            "computedAt", "analysisIntegrity", "forecastRefreshFailed");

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

    /** 실제 읽기 앞뒤에 훅을 둔 프로필 읽기 (테스트 전용 @Primary 빈) */
    static final class HookedProfileReader extends RunwayProfileReader {
        volatile LongConsumer beforeRead = u -> { };
        final List<String> observed = new CopyOnWriteArrayList<>();

        HookedProfileReader(JdbcTemplate jdbc, PlatformTransactionManager tm) {
            super(jdbc, tm);
        }

        @Override
        public Optional<RunwayProfile> read(long userId) {
            observed.add("before:tx=" + TransactionSynchronizationManager.isActualTransactionActive());
            beforeRead.accept(userId);
            Optional<RunwayProfile> p = super.read(userId);
            observed.add("after:tx=" + TransactionSynchronizationManager.isActualTransactionActive());   // 계산기 실행 전 종료
            return p;
        }
    }

    @TestConfiguration
    static class HookConfig {
        @Bean
        @Primary
        HookedProfileReader hookedProfileReader(JdbcTemplate jdbc, PlatformTransactionManager tm) {
            return new HookedProfileReader(jdbc, tm);
        }
    }

    @Autowired private MutableClock clock;
    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private HookedProfileReader hooked;

    private final List<Integer> idleInTxDuringHttp = new CopyOnWriteArrayList<>();

    @BeforeEach
    void reset() {
        clock.set(T0);
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        FAKE.beforeRespond = n -> idleInTxDuringHttp.add(jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM pg_stat_activity
                 WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()
                   AND state LIKE 'idle in transaction%'""", Integer.class));
        hooked.beforeRead = u -> { };
        hooked.observed.clear();
        analyticsClient.circuitBreaker().reset();
    }

    // ------------------------------------------------------------------ data (가짜 fixture만)

    private record Login(long userId, String token, String email) {
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        return new Login(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email), token, email);
    }

    private void monthlyProfile(long u, String asOf) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, ?, 'MONTHLY', 3000000, 25, 0)""", u, LocalDate.parse(asOf));
    }

    private void biweeklyProfile(long u, String asOf) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount,
                    pay_anchor_date, target_savings) VALUES (?, 1000000, ?, 'BIWEEKLY', 1000000, '2019-10-18', 0)""",
                u, LocalDate.parse(asOf));
    }

    private void coverage(long u, String from, String to) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', ?, ?, 1345)""", u,
                UUID.randomUUID().toString().replace("-", "").repeat(2), LocalDate.parse(from), LocalDate.parse(to));
    }

    private void row(long u, String date, String desc, long amount, String type, boolean anomaly) {
        LocalDate d = LocalDate.parse(date);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, anomaly_reason,
                    anomaly_score, row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', ?, ?, ?, ?, ?, ?, ?)""", u, d, desc,
                desc.toLowerCase(), amount, type, "UNCLASSIFIED".equals(type) ? null : "DEFAULT",
                "FIXED".equals(type) ? d.getDayOfMonth() : null, anomaly, anomaly ? "Z_SCORE" : null,
                anomaly ? new BigDecimal("3.100") : null, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 기준일 2019-10-15, 잔액 1,000,000, 월급 3,000,000(25일), 수집 07~09, 5건 (P6-2와 같은 가짜 데이터) */
    private Login basicUser(String email) {
        Login l = login(email);
        monthlyProfile(l.userId(), "2019-10-15");
        rows(l.userId());
        return l;
    }

    private void rows(long u) {
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);
        row(u, "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
    }

    private void snapshot(long u, String month, String asOf, Instant generated) {
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                    long_term_monthly_expense, coverage_ratio)
                VALUES (?, ?, ?, 0, 0, 0, 520000, 189.67, 525880,
                    '[{"name":"Rent","amount":520000,"billing_day":5}]'::jsonb, 900000, 3, 92, FALSE, 'rules-v4.1', ?,
                    525774, 1.00)""", u, LocalDate.parse(month + "-01"), LocalDate.parse(asOf), Timestamp.from(generated));
    }

    private void deadEvent(long u, String type) {
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    retry_count, last_error) VALUES (?, 'TRANSACTION', 1, ?, ?, '{"trigger":"MANUAL_CREATED"}', 'DEAD', 5,
                    'SERVER_ERROR:500')""", UUID.randomUUID(), u, type);
    }

    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "outbox_recoveries", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    private Res runway(Login l, String... extra) {
        List<String> h = new ArrayList<>(List.of("Authorization", bearer(l.token())));
        h.addAll(List.of(extra));
        return get(GET, h.toArray(String[]::new));
    }

    private Res simulate(Login l, String body, String... extra) {
        List<String> h = new ArrayList<>(List.of("Authorization", bearer(l.token())));
        h.addAll(List.of(extra));
        return postJson(SIM, body, h.toArray(String[]::new));
    }

    private static JsonNode ok(Res res) {
        assertThat(res.status()).as(res.body()).isEqualTo(200);
        JsonNode b = res.json();
        assertThat(b.propertyNames()).containsExactlyInAnyOrderElementsOf(FIELDS);
        assertThat(b.get("forecast").propertyNames()).containsExactlyInAnyOrderElementsOf(QUALITY);
        assertThat(b.get("monthlyBalances")).hasSize(60);
        assertThat(b.get("incomeBasis").asString()).isEqualTo("CONFIRMED");   // X12: 런웨이는 항상 확정 소득 기준
        return b;
    }

    private static JsonNode error(Res res, int status, String code) {
        assertThat(res.status()).as(res.body()).isEqualTo(status);
        JsonNode b = res.json();
        assertThat(b.get("code").asString()).isEqualTo(code);
        assertThat(res.body()).doesNotContain("Exception", "at com.", "SELECT", "fake-token");
        return b;
    }

    private static long monthEnd(JsonNode b, String month) {
        for (JsonNode m : b.get("monthlyBalances")) {
            if (m.get("month").asString().equals(month)) {
                return m.get("endBalance").asLong();
            }
        }
        throw new AssertionError(month);
    }

    // ================================================================== 조회

    @Test
    void runwayFromAnalyticsWithoutSideEffectsOrOpenTransactions() {
        Login l = basicUser("ok@example.com");
        String before = dump();
        JsonNode b = ok(runway(l, "X-Request-Id", "trace-runway"));

        ForecastOracle.Expected e = ForecastTestSupport.expectedFrom(FAKE.requests.get(0));
        assertThat(b.get("status").asString()).isEqualTo("SUSTAINABLE");
        assertThat(b.get("monthlyIncome").asLong()).isEqualTo(3_000_000);
        assertThat(b.get("longTermMonthlyExpense").asLong()).isEqualTo(e.longTerm());
        assertThat(b.get("netCashflow").asLong()).isEqualTo(3_000_000 - e.longTerm());
        assertThat(b.get("startDate").asString()).isEqualTo("2019-10-16");   // 프로필 기준일 다음 날
        for (String f : List.of("depletionDate", "depletionMonth", "shortageDate", "recoveryDate", "runwayDays",
                "runwayMonths")) {
            assertThat(b.get(f).isNull()).as(f).isTrue();
        }
        assertThat(b.get("depletesBeyondHorizon").asBoolean()).isFalse();
        assertThat(b.get("minBalance").isIntegralNumber()).isTrue();
        // 10월: 16~31일 16일 × 변동비 일평균 차감, 25일 급여(고정비 결제일 5일은 기간 밖) → 0 방향 버림
        BigDecimal oct = new BigDecimal(1_000_000).subtract(new BigDecimal(e.dailyAverage()).multiply(BigDecimal.valueOf(16)))
                .add(BigDecimal.valueOf(3_000_000));
        assertThat(monthEnd(b, "2019-10")).isEqualTo(oct.longValue());
        assertThat(b.get("monthlyBalances").get(0).get("month").asString()).isEqualTo("2019-10");
        assertThat(b.get("monthlyBalances").get(59).get("month").asString()).isEqualTo("2024-09");
        JsonNode q = b.get("forecast");
        assertThat(q.get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(q.get("fallbackReason").isNull()).isTrue();
        assertThat(q.get("targetMonth").asString()).isEqualTo("2019-10");
        assertThat(q.get("computedAt").asString()).isEqualTo("2026-11-26T12:00:00+09:00");
        assertThat(b.get("staleBalance").asBoolean()).isTrue();

        assertThat(FAKE.calls.get()).isEqualTo(1);
        assertThat(idleInTxDuringHttp).containsExactly(0);                      // HTTP 중 열린 DB 트랜잭션 세션 없음
        assertThat(hooked.observed).containsExactly("before:tx=false", "after:tx=false");   // 상위 트랜잭션 없음, 읽기 후 종료
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void simpleAverageDeductsOnlyTheTotalDailyAverage() {
        Login l = basicUser("simple@example.com");
        analyticsClient.circuitBreaker().transitionToOpenState();
        JsonNode b = ok(runway(l));
        assertThat(b.get("forecast").get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(b.get("forecast").get("dailyAverageScope").asString()).isEqualTo("TOTAL_EXPENSE");
        // 일평균 11,275.49(P6-2 독립 계산), 장기 ⌈1,037,345 × 30.4375 ÷ 92⌉ = 343,198
        assertThat(b.get("longTermMonthlyExpense").asLong()).isEqualTo(343_198);
        assertThat(b.get("netCashflow").asLong()).isEqualTo(2_656_802);
        // 10월 1,000,000 − 16 × 11,275.49 + 3,000,000 = 3,819,592.16, 11월 −30 × 11,275.49 + 3,000,000 → 6,481,327.46
        // (고정비 Rent 520,000을 11/5에 또 뺐다면 5,961,327이 된다)
        assertThat(monthEnd(b, "2019-10")).isEqualTo(3_819_592);
        assertThat(monthEnd(b, "2019-11")).isEqualTo(6_481_327);
    }

    @Test
    void sameAndPreviousMonthSnapshotsKeepTheProfileStartDate() {
        Login l = basicUser("snap@example.com");
        snapshot(l.userId(), "2019-09", "2019-09-20", T0.minus(2, ChronoUnit.DAYS));
        jdbcTemplate.update("UPDATE users SET ledger_version = 3, analysis_version = 2 WHERE id = ?", l.userId());
        analyticsClient.circuitBreaker().transitionToOpenState();
        JsonNode prev = ok(runway(l));                                          // 스냅샷 결과 버전(0,0,0) < 현재: 허용
        assertThat(prev.get("forecast").get("source").asString()).isEqualTo("SNAPSHOT");
        assertThat(prev.get("forecast").get("snapshotMonth").asString()).isEqualTo("2019-09");
        assertThat(prev.get("forecast").get("dataAsOfDate").asString()).isEqualTo("2019-09-20");
        assertThat(prev.get("forecast").get("degraded").asBoolean()).isTrue();
        assertThat(prev.get("startDate").asString()).isEqualTo("2019-10-16");   // dataAsOfDate가 아니라 프로필 기준일
        assertThat(prev.get("longTermMonthlyExpense").asLong()).isEqualTo(525_774);

        snapshot(l.userId(), "2019-10", "2019-10-10", T0.minus(1, ChronoUnit.DAYS));
        JsonNode same = ok(runway(l));
        assertThat(same.get("forecast").get("snapshotMonth").isNull()).isTrue();
        assertThat(same.get("forecast").get("dataAsOfDate").asString()).isEqualTo("2019-10-10");
        assertThat(same.get("forecast").get("generatedAt").asString()).isEqualTo("2026-11-25T12:00:00+09:00");
        assertThat(same.get("startDate").asString()).isEqualTo("2019-10-16");
        assertThat(FAKE.calls.get()).isZero();
    }

    @Test
    void depletingStateFieldsAndStringMonths() {
        Login l = basicUser("deplete@example.com");
        JsonNode b = ok(simulate(l, "{\"payAmount\":0}"));
        assertThat(b.get("status").asString()).isEqualTo("DEPLETING");
        assertThat(b.get("netCashflow").asLong()).isNegative();
        assertThat(b.get("depletionDate").isString()).isTrue();
        assertThat(b.get("depletionMonth").asString()).matches("\\d{4}-\\d{2}");
        assertThat(b.get("runwayDays").isIntegralNumber()).isTrue();
        assertThat(b.get("runwayMonths").isString()).isTrue();
        assertThat(b.get("runwayMonths").asString()).matches("\\d+\\.\\d");
        assertThat(b.get("shortageDate").isNull()).isTrue();
        assertThat(b.get("recoveryDate").isNull()).isTrue();
        assertThat(b.get("minBalance").asLong()).isNegative();                   // 모든 상태에서 반환
    }

    @Test
    void qualityFlagsAndStaleBalanceBoundary() {
        Login l = basicUser("quality@example.com");
        deadEvent(l.userId(), "AnomalyCheckRequested");
        deadEvent(l.userId(), "ForecastRequested");
        JsonNode q = ok(runway(l)).get("forecast");
        assertThat(q.get("analysisIntegrity").asString()).isEqualTo("UNRESOLVED");   // 차단하지 않음
        assertThat(q.get("forecastRefreshFailed").asBoolean()).isTrue();
        assertThat(q.get("source").asString()).isEqualTo("ANALYTICS");

        Login s = login("stale@example.com");
        monthlyProfile(s.userId(), "2026-10-22");                              // T0(KST 11-26) − 35일
        coverage(s.userId(), "2026-07-01", "2026-09-30");
        assertThat(ok(runway(s)).get("staleBalance").asBoolean()).isFalse();
        assertThat(ok(simulate(s, "{\"currentBalance\":5}")).get("staleBalance").asBoolean()).isFalse();
        clock.set(T0.plus(1, ChronoUnit.DAYS));                                // JWT도 앱 Clock으로 판정 → 다시 로그인
        Login s2 = new Login(s.userId(), postJson("/api/v1/auth/login", signupJson(s.email(), "Passw0rd!demo")).json()
                .get("accessToken").asString(), s.email());
        assertThat(ok(runway(s2)).get("staleBalance").asBoolean()).isTrue();
        assertThat(ok(simulate(s2, "{\"currentBalance\":5}")).get("staleBalance").asBoolean()).isTrue();   // 가정값으로 안 바뀜
    }

    // ================================================================== 시뮬레이션

    @Test
    void emptySimulationEqualsTheRunwayAndWritesNothing() {
        Login l = basicUser("empty@example.com");
        String before = dump();
        String got = runway(l).body();
        Res sim = simulate(l, "{}");
        assertThat(sim.status()).isEqualTo(200);
        assertThat(sim.json()).isEqualTo(JSON.readTree(got));
        assertThat(FAKE.calls.get()).isEqualTo(2);                              // 요청마다 Provider 1회
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void assumptionsChangeOnlyTheCalculationAndWriteNothing() {
        Login l = basicUser("assume@example.com");
        String before = dump();

        JsonNode zero = ok(simulate(l, "{\"currentBalance\":0}"));              // 잔액 0 → 다음 날 부족, 25일 급여로 회복
        assertThat(zero.get("status").asString()).isEqualTo("CASH_SHORTAGE");
        assertThat(zero.get("shortageDate").asString()).isEqualTo("2019-10-16");
        assertThat(zero.get("recoveryDate").asString()).isEqualTo("2019-10-25");

        JsonNode earlyPay = ok(simulate(l, "{\"currentBalance\":0,\"payday\":16}"));   // 같은 날 부족·회복
        assertThat(earlyPay.get("shortageDate").asString()).isEqualTo("2019-10-16");
        assertThat(earlyPay.get("recoveryDate").asString()).isEqualTo("2019-10-16");

        JsonNode biweekly = ok(simulate(l,
                "{\"payCycle\":\"BIWEEKLY\",\"payAmount\":1000000,\"payAnchorDate\":\"2019-10-18\",\"payday\":null}"));
        assertThat(biweekly.get("monthlyIncome").asLong()).isEqualTo(2_166_666);   // ⌊1,000,000 × 26 ÷ 12⌋

        assertThat(dump()).isEqualTo(before);                                   // 프로필·버전·이벤트·스냅샷 그대로
        assertThat(jdbcTemplate.queryForObject("SELECT pay_cycle FROM financial_profiles WHERE user_id = ?", String.class,
                l.userId())).isEqualTo("MONTHLY");
    }

    @Test
    void biweeklyProfileCanBeSimulatedAsMonthly() {
        Login l = login("bi@example.com");
        biweeklyProfile(l.userId(), "2019-10-15");
        rows(l.userId());
        assertThat(ok(runway(l)).get("monthlyIncome").asLong()).isEqualTo(2_166_666);
        assertThat(ok(simulate(l, "{\"payCycle\":\"MONTHLY\",\"payday\":1,\"payAnchorDate\":null}")).get("monthlyIncome")
                .asLong()).isEqualTo(1_000_000);
        assertThat(error(simulate(l, "{\"payCycle\":\"MONTHLY\"}"), 400, "INVALID_REQUEST").get("errors").get(0)
                .get("field").asString()).isEqualTo("payday");
    }

    @Test
    void malformedOrForbiddenRequestsAreRejectedBeforeAnyAnalysis() {
        Login l = basicUser("bad@example.com");
        String[][] cases = {
                {"{\"targetSavings\":null}", "targetSavings"}, {"{\"balanceAsOf\":\"2019-10-01\"}", "balanceAsOf"},
                {"{\"userId\":2}", "userId"}, {"{\"profileVersion\":0}", "profileVersion"},
                {"{\"ledgerVersion\":null}", "ledgerVersion"}, {"{\"foo\":1}", "foo"},
                {"{\"currentBalance\":null}", "currentBalance"}, {"{\"currentBalance\":\"100\"}", "currentBalance"},
                {"{\"currentBalance\":1.5}", "currentBalance"}, {"{\"payAmount\":1000000000000}", "payAmount"},
                {"{\"payday\":29}", "payday"}, {"null", "body"}, {"[]", "body"}, {"", "body"}};
        for (String[] c : cases) {
            JsonNode err = error(simulate(l, c[0], "X-Request-Id", "trace-bad"), 400, "INVALID_REQUEST");
            assertThat(err.get("errors").get(0).get("field").asString()).as(c[0]).isEqualTo(c[1]);
            assertThat(err.get("traceId").asString()).isEqualTo("trace-bad");
        }
        error(simulate(l, "{\"currentBalance\":"), 400, "INVALID_REQUEST");    // 깨진 JSON (기존 처리기)
        assertThat(FAKE.calls.get()).isZero();                                  // 형식 오류는 분석을 부르지 않는다
        assertThat(hooked.observed).isEmpty();
    }

    @Test
    void cycleCombinationErrorsNeedTheStoredCycleAndAreStillBadRequests() {
        Login l = basicUser("combo@example.com");
        JsonNode err = error(simulate(l, "{\"payCycle\":\"BIWEEKLY\"}"), 400, "INVALID_REQUEST");
        assertThat(err.get("errors").get(0).get("field").asString()).isEqualTo("payAnchorDate");
        err = error(simulate(l, "{\"payAnchorDate\":\"2019-10-18\"}"), 400, "INVALID_REQUEST");   // MONTHLY 유지
        assertThat(err.get("errors").get(0).get("field").asString()).isEqualTo("payAnchorDate");
        err = error(simulate(l, "{\"payday\":null}"), 400, "INVALID_REQUEST");
        assertThat(err.get("errors").get(0).get("field").asString()).isEqualTo("payday");
        assertThat(FAKE.calls.get()).isEqualTo(3);   // 저장된 주기를 알아야 하므로 프로필을 읽은 뒤 판정(분석 1회씩)
    }

    // ================================================================== 인증·격리·오류

    @Test
    void authenticationIsRequired() {
        error(get(GET), 401, "UNAUTHORIZED");
        error(postJson(SIM, "{}"), 401, "UNAUTHORIZED");
        error(get(GET, "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED");
        error(postJson(SIM, "{}", "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED");
        assertThat(FAKE.calls.get()).isZero();
    }

    @Test
    void usersAreIsolated() {
        Login a = basicUser("a@example.com");
        Login b = login("b@example.com");
        error(runway(b), 422, "PROFILE_REQUIRED");
        error(simulate(b, "{}"), 422, "PROFILE_REQUIRED");
        monthlyProfile(b.userId(), "2019-10-15");
        coverage(b.userId(), "2019-07-01", "2019-09-30");
        row(b.userId(), "2019-08-01", "Coffee", 4_000, "VARIABLE", false);
        ok(runway(a));
        ok(simulate(b, "{}"));
        assertThat(FAKE.requests).hasSize(2);
        assertThat(FAKE.requests.get(0).get("transactions")).hasSize(5);
        assertThat(FAKE.requests.get(1).get("transactions")).hasSize(1);
    }

    @Test
    void businessErrorsUseTheExistingPublicCodes() {
        Login l = login("err@example.com");
        monthlyProfile(l.userId(), "2019-10-15");
        coverage(l.userId(), "2019-09-01", "2019-09-29");                        // 관측 29일
        error(runway(l), 422, "INSUFFICIENT_TRANSACTION_DATA");
        error(simulate(l, "{}"), 422, "INSUFFICIENT_TRANSACTION_DATA");

        Login p = basicUser("pending@example.com");
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'PENDING')""",
                UUID.randomUUID(), p.userId());
        Res pending = runway(p);
        error(pending, 503, "ANALYSIS_IN_PROGRESS");
        assertThat(pending.header("Retry-After")).isNull();
        error(simulate(p, "{}"), 503, "ANALYSIS_IN_PROGRESS");

        Login c = basicUser("contract@example.com");
        FAKE.statusOverride = 400;
        FAKE.errorCode = "INVALID_REQUEST";
        error(runway(c), 500, "INTERNAL_ERROR");
        assertThat(FAKE.calls.get()).isEqualTo(1);
    }

    @Test
    void calculatorOverflowIsUnprocessableWhileTheForecastItselfIsValid() {
        // 허용 범위의 예측 응답: 일평균 290조(NUMERIC(17,2) 안), 31일 예측 8,990조 ≤ 2^53 − 1, 장기 ⌈290조 × 30.4375⌉.
        // 예측 단계는 통과하고(아래 /forecast 200) 런웨이 32일째 잔액이 −(2^53 − 1) 아래로 내려가 계산 단계에서 422.
        Login l = basicUser("range@example.com");
        FAKE.mutate = r -> r.put("variable_daily_average", "290000000000000.00").put("fixed_monthly_total", 0)
                .put("predicted_monthly_expense", 8_990_000_000_000_000L)
                .put("long_term_monthly_expense", 8_826_875_000_000_000L).set("fixed_schedule", r.arrayNode());
        Res forecast = get("/api/v1/me/forecast", "Authorization", bearer(l.token()));
        assertThat(forecast.status()).as(forecast.body()).isEqualTo(200);
        Res res = runway(l, "X-Request-Id", "trace-g4");
        JsonNode err = error(res, 422, "AMOUNT_OUT_OF_RANGE");
        assertThat(err.get("traceId").asString()).isEqualTo("trace-g4");
        assertThat(res.header("X-Request-Id")).isEqualTo("trace-g4");
        error(simulate(l, "{\"currentBalance\":999999999999}"), 422, "AMOUNT_OUT_OF_RANGE");   // 허용 입력 + 결과 범위 초과
    }

    // ================================================================== 데이터 변경 경쟁 (결정적 훅)

    @Test
    void profileChangeAfterTheForecastIsDataChangedWithoutCallingTheProviderAgain() {
        Login l = basicUser("race1@example.com");
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE financial_profiles SET version = version + 1, current_balance = 5 WHERE user_id = ?", u);
        error(runway(l), 409, "DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(1);                              // 상위 재호출 없음

        FAKE.reset();
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE financial_profiles SET balance_as_of = balance_as_of + 1 WHERE user_id = ?", u);   // 기준일만
        error(simulate(l, "{}"), 409, "DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(1);
    }

    @Test
    void ledgerOrAnalysisChangeAfterT1IsNotAnError() {
        Login l = basicUser("race2@example.com");
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE users SET ledger_version = ledger_version + 1, analysis_version = analysis_version + 1 WHERE id = ?",
                u);
        ok(runway(l));                                                          // T1 기준 결과, 이후 변경은 더 새로운 상태
        assertThat(FAKE.calls.get()).isEqualTo(1);
    }

    @Test
    void profileChangeDuringTheForecastIsHandledInsideTheProvider() {
        Login l = basicUser("race3@example.com");
        FAKE.beforeRespond = n -> {
            if (n == 1) {
                jdbcTemplate.update("UPDATE financial_profiles SET version = version + 1, current_balance = 2000000 "
                        + "WHERE user_id = ?", l.userId());
            }
        };
        JsonNode b = ok(runway(l));
        assertThat(FAKE.calls.get()).isEqualTo(2);                              // Provider 내부 재계산 1회 (기존 정책)
        // 재계산 결과는 바뀐 프로필(잔액 2,000,000)로 계산된다: 10월 말 = 2,000,000 − 16 × 일평균 + 3,000,000
        ForecastOracle.Expected e = ForecastTestSupport.expectedFrom(FAKE.requests.get(1));
        BigDecimal oct = new BigDecimal(2_000_000).subtract(new BigDecimal(e.dailyAverage()).multiply(BigDecimal.valueOf(16)))
                .add(BigDecimal.valueOf(3_000_000));
        assertThat(monthEnd(b, "2019-10")).isEqualTo(oct.longValue());
    }
}
