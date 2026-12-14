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
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;

/**
 * {@code POST /api/v1/me/income-simulations} (2026-12-03 P6-7d 개선 WU-C, 이전 P6-4 급여 시뮬레이션 API 통합 테스트를 옮김) — 실제
 * HTTP(JWT·필터) + 테스트 전용 DB + WireMock 가짜 예측기, 실제 {@code ForecastProvider}·{@code RunwayService}·소득 계산기.
 * 증가 구간의 이전 기대값은 그대로 두고, E(유효 환산 월 소득) 기준으로 바뀐 BIWEEKLY 경계와 유지·감소·중단은 승인된 새 계약으로 단언한다.
 * <b>테스트 DB 사용(TRUNCATE)</b> — 2026-12-03 작성·컴파일, P6-7d 수동 데이터 보존 기간에는 미실행. P6-3의 테스트 전용 훅({@link RunwayApiIntegrationTest.HookConfig},
 * 실제 프로필 읽기 직전 DB 변경·Spring 트랜잭션 상태 기록)을 그대로 가져다 쓴다. 실제 FastAPI는 부르지 않는다.
 */
@Import({MutableClock.Config.class, RunwayApiIntegrationTest.HookConfig.class})
class IncomeSimulationApiIntegrationTest extends HttpApiTest {

    private static final String SIM = "/api/v1/me/income-simulations";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    private static final long MAX_AMOUNT = 999_999_999_999L;

    private static final List<String> FIELDS = List.of("currentMonthlyIncome", "requestedMonthlyIncome",
            "effectiveMonthlyIncome", "simulatedPayAmount", "changeType", "incomeChange", "currentNetCashflow", "newNetCashflow",
            "existingDeficit", "newMonthlyDeficit", "targetSavings", "savingsStatus", "savingsShortfall",
            "monthlySurplusAfterSavings", "requiredExpenseReduction", "extraMonthlyBudget", "extraDailyBudget", "newRunway",
            "forecast", "staleBalance", "expectedMonthlyIncome");   // X12 V1: expectedMonthlyIncome 추가 (대상 IRREGULAR만 값)
    private static final List<String> RUNWAY = List.of("status", "monthlyIncome", "longTermMonthlyExpense", "netCashflow",
            "startDate", "depletionDate", "depletionMonth", "depletesBeyondHorizon", "shortageDate", "minBalance",
            "recoveryDate", "runwayDays", "runwayMonths", "monthlyBalances");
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

    @Autowired private MutableClock clock;
    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private RunwayApiIntegrationTest.HookedProfileReader hooked;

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

    private record Login(long userId, String token) {
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        return new Login(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email), token);
    }

    private void monthlyProfile(long u, String asOf, long pay, long savings) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, ?, 'MONTHLY', ?, 25, ?)""", u, LocalDate.parse(asOf), pay, savings);
    }

    private void biweeklyProfile(long u, String asOf, long pay, long savings) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount,
                    pay_anchor_date, target_savings) VALUES (?, 5000000, ?, 'BIWEEKLY', ?, '2019-09-27', ?)""",
                u, LocalDate.parse(asOf), pay, savings);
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

    private void rows(long u) {
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);
        row(u, "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
    }

    /** 기준일 2019-10-15(31일 달), MONTHLY 3,000,000(25일), 저장된 목표 저축 100,000, P6-2·6-3과 같은 가짜 거래 5건 */
    private Login basicUser(String email) {
        Login l = login(email);
        monthlyProfile(l.userId(), "2019-10-15", 3_000_000, 100_000);
        rows(l.userId());
        return l;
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
        for (String f : FIELDS) {
            if (!List.of("changeType", "savingsStatus", "requiredExpenseReduction", "newRunway", "forecast", "staleBalance",
                    "expectedMonthlyIncome").contains(f)) {
                assertThat(b.get(f).isIntegralNumber()).as(f).isTrue();                 // 금액은 JSON 정수
            }
        }
        // 품질 객체·staleBalance는 최상위에 한 번만, newRunway는 런웨이 계산 필드와 60개 월별 잔액만
        assertThat(b.get("staleBalance").isBoolean()).isTrue();
        // X12 V1: 예상 소득 참고값은 정수 또는 null (대상 유형이 IRREGULAR일 때만 값)
        assertThat(b.get("expectedMonthlyIncome").isNull() || b.get("expectedMonthlyIncome").isIntegralNumber()).isTrue();
        // X12 V7: newRunway에는 incomeBasis·expectedMonthlyIncome·expectedNetCashflow를 넣지 않는다 (RUNWAY 목록 그대로)
        assertThat(b.get("newRunway").propertyNames()).containsExactlyInAnyOrderElementsOf(RUNWAY);
        assertThat(b.get("newRunway").get("monthlyBalances")).hasSize(60);
        assertThat(b.get("requiredExpenseReduction").propertyNames()).containsExactlyInAnyOrder("toBreakEven", "toMeetSavings");
        return b;
    }

    private static JsonNode error(Res res, int status, String code) {
        assertThat(res.status()).as(res.body()).isEqualTo(status);
        JsonNode b = res.json();
        assertThat(b.get("code").asString()).isEqualTo(code);
        assertThat(res.body()).doesNotContain("Exception", "at com.", "SELECT", "fake-token");
        return b;
    }

    private long expectedLongTerm() {
        return ForecastTestSupport.expectedFrom(FAKE.requests.get(0)).longTerm();
    }

    // ================================================================== 정상 계산

    @Test
    void monthlyRaiseWithoutSideEffectsOrOpenTransactions() {
        Login l = basicUser("monthly@example.com");
        String before = dump();
        JsonNode b = ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}", "X-Request-Id", "trace-income"));
        long lt = expectedLongTerm();
        assertThat(lt).isLessThan(3_000_000);                                             // 흑자 → 상계 0
        assertThat(b.get("currentMonthlyIncome").asLong()).isEqualTo(3_000_000);
        assertThat(b.get("requestedMonthlyIncome").asLong()).isEqualTo(3_500_000);
        assertThat(b.get("simulatedPayAmount").asLong()).isEqualTo(3_500_000);
        assertThat(b.get("effectiveMonthlyIncome").asLong()).isEqualTo(3_500_000);
        assertThat(b.get("incomeChange").asLong()).isEqualTo(500_000);
        assertThat(b.get("existingDeficit").asLong()).isZero();
        assertThat(b.get("targetSavings").asLong()).isEqualTo(100_000);                  // 생략 → 프로필 값
        assertThat(b.get("extraMonthlyBudget").asLong()).isEqualTo(400_000);
        assertThat(b.get("extraDailyBudget").asLong()).isEqualTo(12_903);                 // 400,000 ÷ 31 버림
        assertThat(b.get("newMonthlyDeficit").asLong()).isZero();
        assertThat(b.get("changeType").asString()).isEqualTo("INCREASE");
        assertThat(b.get("newNetCashflow").asLong()).isEqualTo(3_500_000 - lt);
        assertThat(b.get("monthlySurplusAfterSavings").asLong()).isEqualTo(3_500_000 - lt - 100_000);
        assertThat(b.get("savingsStatus").asString()).isEqualTo("ACHIEVABLE");
        assertThat(b.get("forecast").get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(b.get("forecast").get("computedAt").asString()).isEqualTo("2026-11-26T12:00:00+09:00");

        // 재시뮬레이션 = 회당 급여만 바꾼 런웨이 시뮬레이션과 같은 상태·소진일
        JsonNode runway = JSON.readTree(postJson("/api/v1/me/runway/simulations", "{\"payAmount\":3500000}",
                "Authorization", bearer(l.token())).body());
        assertThat(b.get("newRunway").get("status").asString()).isEqualTo(runway.get("status").asString());
        assertThat(b.get("newRunway").get("depletionDate")).isEqualTo(runway.get("depletionDate"));

        assertThat(FAKE.calls.get()).isEqualTo(2);                                        // 요청마다 Provider 1회
        assertThat(idleInTxDuringHttp).containsOnly(0);
        assertThat(hooked.observed.subList(0, 2)).containsExactly("before:tx=false", "after:tx=false");
        assertThat(dump()).isEqualTo(before);                                             // 프로필·목표 저축·버전·이벤트 그대로
    }

    @Test
    void biweeklyRaiseMatchesTheDatasetArithmetic() {
        Login l = login("biweekly@example.com");
        biweeklyProfile(l.userId(), "2019-10-15", 2_690_000, 0);
        rows(l.userId());
        JsonNode b = ok(simulate(l, "{\"requestedMonthlyIncome\":6500000,\"targetSavings\":300000}"));
        assertThat(b.get("currentMonthlyIncome").asLong()).isEqualTo(5_828_333);
        assertThat(b.get("incomeChange").asLong()).isEqualTo(671_667);
        assertThat(b.get("extraMonthlyBudget").asLong()).isEqualTo(371_667);
        assertThat(b.get("extraDailyBudget").asLong()).isEqualTo(11_989);
        assertThat(b.get("simulatedPayAmount").asLong()).isEqualTo(3_000_000);
        assertThat(b.get("effectiveMonthlyIncome").asLong()).isEqualTo(6_500_000);

        JsonNode below = ok(simulate(l, "{\"requestedMonthlyIncome\":6500001}"));              // 유효 환산 < 요청
        assertThat(below.get("effectiveMonthlyIncome").asLong()).isEqualTo(6_500_000);
        assertThat(below.get("requestedMonthlyIncome").asLong()).isEqualTo(6_500_001);
        // 승인된 E 기준 계약(2026-12-03 D9): 증가량은 유효 환산 월 소득 기준이다(이전 N 기준 671,668 → 671,667)
        assertThat(below.get("incomeChange").asLong()).isEqualTo(671_667);
        JsonNode plusOne = ok(simulate(l, "{\"requestedMonthlyIncome\":5828334}"));   // 요청 +1원 → 회당 2,690,000 그대로
        assertThat(plusOne.get("effectiveMonthlyIncome").asLong()).isEqualTo(5_828_333);
        assertThat(plusOne.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(plusOne.get("incomeChange").asLong()).isZero();                       // 이전 N 기준 계약은 1
        assertThat(plusOne.get("extraMonthlyBudget").asLong()).isZero();
    }

    @Test
    void requestedIncomeRisesWhileThePayAndEffectiveIncomeStayTheSame() {
        Login l = login("boundary@example.com");
        biweeklyProfile(l.userId(), "2019-10-15", 12, 0);
        rows(l.userId());
        JsonNode b = ok(simulate(l, "{\"requestedMonthlyIncome\":27}"));
        assertThat(b.get("currentMonthlyIncome").asLong()).isEqualTo(26);
        assertThat(b.get("simulatedPayAmount").asLong()).isEqualTo(12);
        assertThat(b.get("effectiveMonthlyIncome").asLong()).isEqualTo(26);
        assertThat(b.get("requestedMonthlyIncome").asLong()).isEqualTo(27);
        assertThat(b.get("changeType").asString()).isEqualTo("UNCHANGED");             // E = C (이전 N 기준 증가량 1)
        assertThat(b.get("incomeChange").asLong()).isZero();
        JsonNode runway = JSON.readTree(get("/api/v1/me/runway", "Authorization", bearer(l.token())).body());
        assertThat(b.get("newRunway").get("status").asString()).isEqualTo(runway.get("status").asString());   // 재시뮬레이션 = 현재
        assertThat(b.get("newRunway").get("depletionDate")).isEqualTo(runway.get("depletionDate"));
    }

    @Test
    void targetSavingsOmittedNullZeroAndValueAndDeficitOffset() {
        Login l = login("deficit@example.com");
        monthlyProfile(l.userId(), "2019-10-15", 500_000, 30_000);
        rows(l.userId());
        JsonNode first = ok(simulate(l, "{\"requestedMonthlyIncome\":510000}"));
        long deficit = expectedLongTerm() - 500_000;                                     // 현재 net < 0
        assertThat(deficit).isPositive();
        assertThat(first.get("existingDeficit").asLong()).isEqualTo(deficit);
        assertThat(first.get("targetSavings").asLong()).isEqualTo(30_000);               // 생략 = 프로필 값
        assertThat(first.get("extraMonthlyBudget").asLong()).isZero();
        assertThat(first.get("newMonthlyDeficit").asLong()).isEqualTo(deficit - 10_000);

        long delta = 1_000_000 - 500_000;
        JsonNode nul = ok(simulate(l, "{\"requestedMonthlyIncome\":1000000,\"targetSavings\":null}"));
        assertThat(nul.get("targetSavings").asLong()).isZero();
        assertThat(nul.get("extraMonthlyBudget").asLong()).isEqualTo(delta - deficit);
        assertThat(nul.get("newMonthlyDeficit").asLong()).isZero();
        JsonNode zero = ok(simulate(l, "{\"requestedMonthlyIncome\":1000000,\"targetSavings\":0}"));
        assertThat(zero.get("extraMonthlyBudget").asLong()).isEqualTo(delta - deficit);
        JsonNode value = ok(simulate(l, "{\"requestedMonthlyIncome\":1000000,\"targetSavings\":50000}"));
        assertThat(value.get("targetSavings").asLong()).isEqualTo(50_000);
        assertThat(value.get("extraMonthlyBudget").asLong()).isEqualTo(delta - deficit - 50_000);
        assertThat(value.get("extraDailyBudget").asLong()).isEqualTo((delta - deficit - 50_000) / 31);
        assertThat(jdbcTemplate.queryForObject("SELECT target_savings FROM financial_profiles WHERE user_id = ?", Long.class,
                l.userId())).isEqualTo(30_000);                                          // 저장하지 않는다
    }

    @Test
    void extraDailyBudgetUsesTheTargetMonthDays() {
        // 거래 없는 수집 기간(관측 92일) → 장기 지출 0. 월급 1,000,000 → 1,290,000, 저축 0 → 추가 월 290,000
        Login leap = login("leap@example.com");
        monthlyProfile(leap.userId(), "2020-02-15", 1_000_000, 0);
        coverage(leap.userId(), "2019-11-01", "2020-01-31");
        assertThat(ok(simulate(leap, "{\"requestedMonthlyIncome\":1290000}")).get("extraDailyBudget").asLong()).isEqualTo(10_000);
        Login feb = login("feb@example.com");
        monthlyProfile(feb.userId(), "2019-02-15", 1_000_000, 0);
        coverage(feb.userId(), "2018-11-01", "2019-01-31");
        assertThat(ok(simulate(feb, "{\"requestedMonthlyIncome\":1290000}")).get("extraDailyBudget").asLong()).isEqualTo(10_357);
    }

    // ================================================================== 요청 검증

    @Test
    void malformedOrForbiddenRequestsAreRejectedBeforeAnyAnalysis() {
        Login l = basicUser("bad@example.com");
        String[][] cases = {{"{}", "requestedMonthlyIncome"}, {"{\"requestedMonthlyIncome\":null}", "requestedMonthlyIncome"},
                {"{\"requestedMonthlyIncome\":-1}", "requestedMonthlyIncome"}, {"{\"requestedMonthlyIncome\":1000000000000}", "requestedMonthlyIncome"},
                {"{\"requestedMonthlyIncome\":\"3500000\"}", "requestedMonthlyIncome"}, {"{\"requestedMonthlyIncome\":3500000.5}", "requestedMonthlyIncome"},
                {"{\"requestedMonthlyIncome\":3500000,\"targetSavings\":-1}", "targetSavings"},
                {"{\"requestedMonthlyIncome\":3500000,\"targetSavings\":1000000000000}", "targetSavings"},
                {"{\"requestedMonthlyIncome\":3500000,\"userId\":null}", "userId"},
                {"{\"requestedMonthlyIncome\":3500000,\"currentBalance\":null}", "currentBalance"},
                {"{\"requestedMonthlyIncome\":3500000,\"balanceAsOf\":\"2019-10-01\"}", "balanceAsOf"},
                {"{\"requestedMonthlyIncome\":3500000,\"payCycle\":null}", "payCycle"},
                {"{\"requestedMonthlyIncome\":3500000,\"payAmount\":1}", "payAmount"},
                // X12: payday·payAnchorDate는 유형 전환 입력이 되었다. null의 허용 여부는 저장된 유형에 따라 정해지므로(분석 뒤 병합),
                // 분석 전에 거부되는 형식 오류로 바꿨다. 요청 필드가 아닌 expectedMonthlyIncome은 null이어도 거부한다
                {"{\"requestedMonthlyIncome\":3500000,\"payday\":0}", "payday"},
                {"{\"requestedMonthlyIncome\":3500000,\"payAnchorDate\":\"2019/10/01\"}", "payAnchorDate"},
                {"{\"requestedMonthlyIncome\":3500000,\"workDays\":\"MON\"}", "workDays"},
                {"{\"requestedMonthlyIncome\":3500000,\"payCycle\":\"YEARLY\"}", "payCycle"},
                {"{\"requestedMonthlyIncome\":3500000,\"expectedMonthlyIncome\":null}", "expectedMonthlyIncome"},
                {"{\"requestedMonthlyIncome\":3500000,\"profileVersion\":0}", "profileVersion"},
                {"{\"requestedMonthlyIncome\":3500000,\"ledgerVersion\":null}", "ledgerVersion"},
                {"{\"requestedMonthlyIncome\":3500000,\"analysisVersion\":null}", "analysisVersion"},
                {"{\"requestedMonthlyIncome\":3500000,\"foo\":1}", "foo"},
                {"", "body"}, {"null", "body"}, {"[]", "body"}, {"\"x\"", "body"}, {"1", "body"}};
        for (String[] c : cases) {
            JsonNode err = error(simulate(l, c[0], "X-Request-Id", "trace-bad"), 400, "INVALID_REQUEST");
            assertThat(err.get("errors").get(0).get("field").asString()).as(c[0]).isEqualTo(c[1]);
            assertThat(err.get("traceId").asString()).isEqualTo("trace-bad");
        }
        error(simulate(l, "{\"requestedMonthlyIncome\":"), 400, "INVALID_REQUEST");          // 깨진 JSON (기존 처리기)
        assertThat(FAKE.calls.get()).isZero();
        assertThat(hooked.observed).isEmpty();
    }

    /** 이전 INVALID_INCOME_INCREASE(400) 대상이던 유지·감소·0원은 새 계약에서 정상 계산이다 */
    @Test
    void unchangedDecreasedAndStoppedIncomeAreSimulated() {
        Login l = basicUser("change@example.com");
        long lt;
        JsonNode same = ok(simulate(l, "{\"requestedMonthlyIncome\":3000000}"));
        lt = expectedLongTerm();
        assertThat(same.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(same.get("incomeChange").asLong()).isZero();
        assertThat(same.get("extraMonthlyBudget").asLong()).isZero();
        JsonNode runway = JSON.readTree(get("/api/v1/me/runway", "Authorization", bearer(l.token())).body());
        assertThat(same.get("newRunway").get("monthlyBalances")).isEqualTo(runway.get("monthlyBalances"));   // 유지 = 현재 런웨이

        JsonNode down = ok(simulate(l, "{\"requestedMonthlyIncome\":2999999}"));
        assertThat(down.get("changeType").asString()).isEqualTo("DECREASE");
        assertThat(down.get("incomeChange").asLong()).isEqualTo(-1);
        assertThat(down.get("extraMonthlyBudget").asLong()).isZero();

        JsonNode stop = ok(simulate(l, "{\"requestedMonthlyIncome\":0}"));
        assertThat(stop.get("changeType").asString()).isEqualTo("STOPPED");
        assertThat(stop.get("newNetCashflow").asLong()).isEqualTo(-lt);
        assertThat(stop.get("newMonthlyDeficit").asLong()).isEqualTo(lt);
        assertThat(stop.get("requiredExpenseReduction").get("toBreakEven").asLong()).isEqualTo(lt);
        assertThat(stop.get("requiredExpenseReduction").get("toMeetSavings").asLong()).isEqualTo(lt + 100_000);
        assertThat(stop.get("savingsStatus").asString()).isEqualTo("NOT_ACHIEVABLE");
        assertThat(stop.get("extraMonthlyBudget").asLong()).isZero();
        assertThat(FAKE.calls.get()).isEqualTo(4);                                       // 요청마다 Provider 1회 (런웨이 1회 포함)
    }

    /** 이전 급여 시뮬레이션 경로는 제거되었다 (P7 전 의도적 계약 변경) */
    @Test
    void theOldSalarySimulationPathIsGone() {
        Login l = basicUser("old@example.com");
        Res old = postJson("/api/v1/me/salary-simulations", "{\"newMonthlyIncome\":3500000}", "Authorization",
                bearer(l.token()));
        assertThat(old.status()).isEqualTo(404);
        assertThat(FAKE.calls.get()).isZero();
    }

    // ================================================================== 인증·격리

    @Test
    void authenticationIsRequired() {
        error(postJson(SIM, "{\"requestedMonthlyIncome\":1}"), 401, "UNAUTHORIZED");
        error(postJson(SIM, "{\"requestedMonthlyIncome\":1}", "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED");
        assertThat(FAKE.calls.get()).isZero();
    }

    @Test
    void usersAndTheirTargetSavingsAreIsolated() {
        Login a = basicUser("a@example.com");                                            // 저축 100,000, 거래 5건
        Login b = login("b@example.com");
        error(simulate(b, "{\"requestedMonthlyIncome\":4000000}"), 422, "PROFILE_REQUIRED");
        monthlyProfile(b.userId(), "2019-10-15", 3_000_000, 7_000);
        coverage(b.userId(), "2019-07-01", "2019-09-30");
        row(b.userId(), "2019-08-01", "Coffee", 4_000, "VARIABLE", false);
        assertThat(ok(simulate(a, "{\"requestedMonthlyIncome\":3500000}")).get("targetSavings").asLong()).isEqualTo(100_000);
        assertThat(ok(simulate(b, "{\"requestedMonthlyIncome\":3500000}")).get("targetSavings").asLong()).isEqualTo(7_000);
        assertThat(FAKE.requests.get(0).get("transactions")).hasSize(5);
        assertThat(FAKE.requests.get(1).get("transactions")).hasSize(1);
    }

    // ================================================================== 품질

    @Test
    void forecastQualityForEverySource() {
        Login l = basicUser("quality@example.com");
        deadEvent(l.userId(), "AnomalyCheckRequested");
        deadEvent(l.userId(), "ForecastRequested");
        JsonNode q = ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}")).get("forecast");
        assertThat(q.get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(q.get("analysisIntegrity").asString()).isEqualTo("UNRESOLVED");     // 차단하지 않음
        assertThat(q.get("forecastRefreshFailed").asBoolean()).isTrue();
        assertThat(q.get("fallbackReason").isNull()).isTrue();
        assertThat(q.get("generatedAt").isNull()).isTrue();

        analyticsClient.circuitBreaker().transitionToOpenState();
        JsonNode simple = ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}")).get("forecast");
        assertThat(simple.get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(simple.get("dailyAverageScope").asString()).isEqualTo("TOTAL_EXPENSE");

        snapshot(l.userId(), "2019-09", "2019-09-20", T0.minus(2, ChronoUnit.DAYS));
        JsonNode prev = ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}")).get("forecast");
        assertThat(prev.get("source").asString()).isEqualTo("SNAPSHOT");
        assertThat(prev.get("snapshotMonth").asString()).isEqualTo("2019-09");
        assertThat(prev.get("dataAsOfDate").asString()).isEqualTo("2019-09-20");

        snapshot(l.userId(), "2019-10", "2019-10-10", T0.minus(1, ChronoUnit.DAYS));
        JsonNode same = ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}"));
        assertThat(same.get("forecast").get("snapshotMonth").isNull()).isTrue();
        assertThat(same.get("forecast").get("generatedAt").asString()).isEqualTo("2026-11-25T12:00:00+09:00");
        assertThat(same.get("forecast").get("degraded").asBoolean()).isTrue();
        // 같은 달 스냅샷의 장기 지출 525,774 → 흑자, 상계 0 → 추가 월 400,000 (저장된 저축 100,000)
        assertThat(same.get("extraMonthlyBudget").asLong()).isEqualTo(400_000);
    }

    // ================================================================== 오류·정합성

    @Test
    void businessErrorsUseTheExistingPublicCodes() {
        Login l = login("err@example.com");
        monthlyProfile(l.userId(), "2019-10-15", 3_000_000, 0);
        coverage(l.userId(), "2019-09-01", "2019-09-29");                                // 관측 29일
        error(simulate(l, "{\"requestedMonthlyIncome\":3500000}"), 422, "INSUFFICIENT_TRANSACTION_DATA");

        Login p = basicUser("pending@example.com");
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'PENDING')""",
                UUID.randomUUID(), p.userId());
        Res pending = simulate(p, "{\"requestedMonthlyIncome\":3500000}");
        error(pending, 503, "ANALYSIS_IN_PROGRESS");
        assertThat(pending.header("Retry-After")).isNull();

        Login c = basicUser("contract@example.com");
        FAKE.statusOverride = 400;
        FAKE.errorCode = "INVALID_REQUEST";
        error(simulate(c, "{\"requestedMonthlyIncome\":3500000}"), 500, "INTERNAL_ERROR");
    }

    @Test
    void profileOrTargetSavingsChangeAfterTheForecastIsDataChanged() {
        Login l = basicUser("race@example.com");
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE financial_profiles SET target_savings = 1, version = version + 1 WHERE user_id = ?", u);
        error(simulate(l, "{\"requestedMonthlyIncome\":3500000}"), 409, "DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(1);                                       // 상위 재호출 없음

        FAKE.reset();
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE financial_profiles SET pay_amount = 1, version = version + 1 WHERE user_id = ?", u);
        error(simulate(l, "{\"requestedMonthlyIncome\":3500000}"), 409, "DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(1);

        FAKE.reset();
        hooked.beforeRead = u -> jdbcTemplate.update(
                "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);   // T1 이후 원장만 변경
        ok(simulate(l, "{\"requestedMonthlyIncome\":3500000}"));
    }

    // ================================================================== G4

    @Test
    void reSimulationOverflowIsUnprocessableWhileTheForecastIsValid() {
        // P6-3과 같은 허용 예측 응답(일평균 290조, 31일 예측 8,990조 ≤ 2^53 − 1): 예측 API 200, 급여 재시뮬레이션은 범위 초과 422
        Login l = basicUser("range@example.com");
        FAKE.mutate = r -> r.put("variable_daily_average", "290000000000000.00").put("fixed_monthly_total", 0)
                .put("predicted_monthly_expense", 8_990_000_000_000_000L)
                .put("long_term_monthly_expense", 8_826_875_000_000_000L).set("fixed_schedule", r.arrayNode());
        assertThat(get("/api/v1/me/forecast", "Authorization", bearer(l.token())).status()).isEqualTo(200);
        Res res = simulate(l, "{\"requestedMonthlyIncome\":" + MAX_AMOUNT + "}", "X-Request-Id", "trace-g4");
        assertThat(error(res, 422, "AMOUNT_OUT_OF_RANGE").get("traceId").asString()).isEqualTo("trace-g4");
    }

    @Test
    void oneTrillionWonTransactions9008TimesAreOutOfRangeForEveryQuery() {
        // AGENTS §9.3: 1조 원(입력 상한 999,999,999,999) 거래 9,008건. 수집 30일 → 31일 예측 ⌈합 × 31 ÷ 30⌉ ≈ 9.3 × 10^15 > 2^53 − 1
        Login l = login("trillion@example.com");
        monthlyProfile(l.userId(), "2019-10-15", 3_000_000, 0);
        coverage(l.userId(), "2019-09-01", "2019-09-30");
        List<Object[]> batch = new ArrayList<>();
        for (int i = 0; i < 9_008; i++) {
            LocalDate d = LocalDate.of(2019, 9, 1 + i % 30);
            batch.add(new Object[] {l.userId(), d, "Big" + i, "big" + i, MAX_AMOUNT,
                    UUID.randomUUID().toString().replace("-", "").repeat(2)});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, is_anomaly, row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT', FALSE, ?)""", batch);
        String before = dump();
        error(get("/api/v1/me/forecast", "Authorization", bearer(l.token())), 422, "AMOUNT_OUT_OF_RANGE");
        error(get("/api/v1/me/runway", "Authorization", bearer(l.token())), 422, "AMOUNT_OUT_OF_RANGE");
        error(postJson("/api/v1/me/runway/simulations", "{\"currentBalance\":0}", "Authorization", bearer(l.token())), 422,
                "AMOUNT_OUT_OF_RANGE");
        error(simulate(l, "{\"requestedMonthlyIncome\":3500000}"), 422, "AMOUNT_OUT_OF_RANGE");
        assertThat(dump()).isEqualTo(before);
    }
}
