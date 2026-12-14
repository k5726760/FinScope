package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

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
 * PX X11 런웨이 조회·가정 시뮬레이션(API §5.2·§5.3)과 소득 시뮬레이션(API §5.4)의 WEEKLY·DAILY·NONE — 실제 HTTP + 테스트 전용 DB +
 * WireMock 가짜 예측기(가짜 fixture만). 환산·역환산 기대값은 공식으로 따로 계산한 값이다:
 * WEEKLY 100,000 → 433,333, N = 1,000,000 → P 230,769·E 999,999 / DAILY 100,000·k = 5 → 2,166,666, N = 3,000,000 → P 138,461·
 * E 2,999,988 / DAILY 100,000·k = 2 → 866,666 / NONE → 0. 시뮬레이션은 저장하지 않으므로 DB 전체가 그대로여야 한다.
 */
@Import(MutableClock.Config.class)
class IncomeTypesSimulationX11IntegrationTest extends HttpApiTest {

    private static final String RUNWAY = "/api/v1/me/runway";
    private static final String RUNWAY_SIM = "/api/v1/me/runway/simulations";
    private static final String INCOME_SIM = "/api/v1/me/income-simulations";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();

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

    @BeforeEach
    void reset() {
        clock.set(T0);
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        analyticsClient.circuitBreaker().reset();
    }

    // ------------------------------------------------------------------ data (가짜 fixture만)

    private record Login(long userId, String token) {
    }

    private Login user(String email, String cycle, long pay, Integer payday, String anchor, Integer workDays) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    pay_anchor_date, work_days, target_savings) VALUES (?, 5000000, ?, ?, ?, ?, ?, ?, 0)""", u,
                LocalDate.parse("2019-10-15"), cycle, pay, payday, anchor == null ? null : LocalDate.parse(anchor), workDays);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-07-01', DATE '2019-09-30', 1345)""",
                u, UUID.randomUUID().toString().replace("-", "").repeat(2));
        row(u, "2019-07-05", "Rent", 500_000, "FIXED");
        row(u, "2019-09-05", "Rent", 520_000, "FIXED");
        row(u, "2019-08-10", "Food", 12_345, "VARIABLE");
        return new Login(u, token);
    }

    private void row(long u, String date, String desc, long amount, String type) {
        LocalDate d = LocalDate.parse(date);
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, anomaly_score,
                    row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', ?, 'DEFAULT', ?, FALSE, ?, ?)""", u, d, desc,
                desc.toLowerCase(), amount, type, "FIXED".equals(type) ? d.getDayOfMonth() : null, (BigDecimal) null,
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "import_batches")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    private Res call(Login l, String path, String body) {
        return postJson(path, body, "Authorization", bearer(l.token()));
    }

    private static JsonNode ok(Res res) {
        assertThat(res.status()).as(res.body()).isEqualTo(200);
        return res.json();
    }

    private static JsonNode bad(Res res, String field, String reason) {
        assertThat(res.status()).as(res.body()).isEqualTo(400);
        JsonNode b = res.json();
        assertThat(b.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(b.get("errors")).hasSize(1);
        assertThat(b.get("errors").get(0).get("field").asString()).isEqualTo(field);
        assertThat(b.get("errors").get(0).get("reason").asString()).isEqualTo(reason);
        return b.get("errors").get(0);
    }

    // ================================================================== 런웨이 조회·소득 시뮬레이션

    @Test
    void weeklyRunwayUsesTheConvertedIncomeAndTheSimulationKeepsThePayForTheSameIncome() {
        Login l = user("x11-sim-weekly@example.com", "WEEKLY", 100_000, null, "2019-09-27", null);
        JsonNode runway = ok(get(RUNWAY, "Authorization", bearer(l.token())));
        assertThat(runway.get("monthlyIncome").asLong()).isEqualTo(433_333);
        assertThat(runway.get("monthlyBalances")).hasSize(60);
        String before = dump();

        JsonNode same = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":433333}"));
        assertThat(same.get("currentMonthlyIncome").asLong()).isEqualTo(433_333);
        assertThat(same.get("simulatedPayAmount").asLong()).isEqualTo(100_000);
        assertThat(same.get("effectiveMonthlyIncome").asLong()).isEqualTo(433_333);
        assertThat(same.get("changeType").asString()).isEqualTo("UNCHANGED");

        JsonNode raise = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1000000}"));
        assertThat(raise.get("simulatedPayAmount").asLong()).isEqualTo(230_769);
        assertThat(raise.get("effectiveMonthlyIncome").asLong()).isEqualTo(999_999);
        assertThat(raise.get("changeType").asString()).isEqualTo("INCREASE");
        assertThat(raise.get("newRunway").get("monthlyIncome").asLong()).isEqualTo(999_999);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void dailyRunwayAndSimulationUseTheWorkDayCount() {
        Login l = user("x11-sim-daily@example.com", "DAILY", 100_000, null, null, 31);
        assertThat(ok(get(RUNWAY, "Authorization", bearer(l.token()))).get("monthlyIncome").asLong()).isEqualTo(2_166_666);
        String before = dump();
        JsonNode r = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":3000000}"));
        assertThat(r.get("currentMonthlyIncome").asLong()).isEqualTo(2_166_666);
        assertThat(r.get("simulatedPayAmount").asLong()).isEqualTo(138_461);
        assertThat(r.get("effectiveMonthlyIncome").asLong()).isEqualTo(2_999_988);
        JsonNode same = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":2166666}"));
        assertThat(same.get("simulatedPayAmount").asLong()).isEqualTo(100_000);
        assertThat(same.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void noneSimulatesOnlyZeroIncomeAndAsksForAPayTypeOtherwise() {
        Login l = user("x11-sim-none@example.com", "NONE", 0, null, null, null);
        JsonNode runway = ok(get(RUNWAY, "Authorization", bearer(l.token())));
        assertThat(runway.get("monthlyIncome").asLong()).isZero();
        assertThat(runway.get("netCashflow").asLong()).isEqualTo(-runway.get("longTermMonthlyExpense").asLong());
        assertThat(runway.get("status").asString()).isEqualTo("DEPLETING");   // 계산을 생략하지 않는다
        String before = dump();

        JsonNode zero = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":0}"));
        assertThat(zero.get("currentMonthlyIncome").asLong()).isZero();
        assertThat(zero.get("simulatedPayAmount").asLong()).isZero();
        assertThat(zero.get("effectiveMonthlyIncome").asLong()).isZero();
        assertThat(zero.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(zero.get("newRunway").get("monthlyIncome").asLong()).isZero();

        JsonNode e = bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1}"), "payCycle",
                "must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0");
        // X12 V4: 유형 전환 필드가 생겨 사용자 문구를 의도적으로 바꿨다(reason·필드·유형은 그대로)
        assertThat(e.get("message").asString()).isEqualTo("변경할 소득 유형을 함께 입력해 주세요.");
        // X12: payCycle은 유형 전환 입력이 되었다. 바꾸면 새 유형의 지급 일정이 필수다
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"MONTHLY\"}"), "payday",
                "is required when payCycle changes");
        // 엄격한 요청 검증은 그대로: 등록되지 않은 필드는 값과 관계없이 거부
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payAmount\":1}"), "payAmount",
                "unknown or not allowed field");
        assertThat(dump()).isEqualTo(before);
    }

    // ================================================================== 런웨이 가정 시뮬레이션

    @Test
    void runwayAssumptionsSwitchTypesWithoutStoringAnything() {
        Login l = user("x11-sim-switch@example.com", "MONTHLY", 3_000_000, 25, null, null);
        String before = dump();

        JsonNode daily = ok(call(l, RUNWAY_SIM, "{\"payCycle\":\"DAILY\",\"workDays\":[\"FRI\",\"MON\"],\"payAmount\":100000}"));
        assertThat(daily.get("monthlyIncome").asLong()).isEqualTo(866_666);

        JsonNode weekly = ok(call(l, RUNWAY_SIM, "{\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2019-09-27\",\"payAmount\":100000}"));
        assertThat(weekly.get("monthlyIncome").asLong()).isEqualTo(433_333);

        JsonNode none = ok(call(l, RUNWAY_SIM, "{\"payCycle\":\"NONE\"}"));   // 저장된 3,000,000을 물려받지 않는다
        assertThat(none.get("monthlyIncome").asLong()).isZero();
        assertThat(none.get("netCashflow").asLong()).isEqualTo(-none.get("longTermMonthlyExpense").asLong());

        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"NONE\",\"payAmount\":1}"), "payAmount", "must be 0 when payCycle is NONE");
        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"WEEKLY\"}"), "payAnchorDate", "is required when payCycle changes");
        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"DAILY\"}"), "workDays", "is required when payCycle changes");
        bad(call(l, RUNWAY_SIM, "{\"workDays\":[\"MON\"]}"), "workDays", "must be null when payCycle is MONTHLY");
        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"DAILY\",\"workDays\":[]}"), "workDays",
                "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN");
        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"DAILY\",\"workDays\":\"MON\"}"), "workDays", "invalid value");
        bad(call(l, RUNWAY_SIM, "{\"payCycle\":\"YEARLY\"}"), "payCycle", "must be MONTHLY or BIWEEKLY");   // X12: IRREGULAR는 허용됨
        assertThat(dump()).isEqualTo(before);
    }
}
