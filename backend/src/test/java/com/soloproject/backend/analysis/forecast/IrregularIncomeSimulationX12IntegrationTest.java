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
 * PX X12 런웨이 조회·가정 시뮬레이션(API §5.2·§5.3)의 IRREGULAR·예상 월 소득과 소득 시뮬레이션(API §5.4)의 소득 유형 전환(R24, V1~V7) —
 * 실제 HTTP + 테스트 전용 DB + WireMock 가짜 예측기(가짜 fixture만). 역환산 기대값은 공식으로 따로 계산한 값이다(계산 기록:
 * test-evidence/x12-design-review-20261214/10-independent-examples.txt):
 * MONTHLY 3,000,000 → WEEKLY P 692,307·E 2,999,997 / BIWEEKLY P 1,384,615·E 2,999,999 / DAILY 월~금 P 138,461·E 2,999,988 /
 * DAILY 월·수·금 P 230,769·E 2,999,997, WEEKLY 100,000(C 433,333) → anchor 하루 이동 P 99,999·E 433,329, BIWEEKLY P 199,999·E 433,331.
 * 시뮬레이션은 저장하지 않으므로 DB 전체가 그대로여야 한다.
 */
@Import(MutableClock.Config.class)
class IrregularIncomeSimulationX12IntegrationTest extends HttpApiTest {

    private static final String RUNWAY = "/api/v1/me/runway";
    private static final String RUNWAY_SIM = "/api/v1/me/runway/simulations";
    private static final String INCOME_SIM = "/api/v1/me/income-simulations";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();
    /** newRunway에 넣지 않는 런웨이 응답 필드 (V7) */
    private static final List<String> RUNWAY_ONLY = List.of("incomeBasis", "expectedMonthlyIncome", "expectedNetCashflow");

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

    private Login user(String email, String cycle, long pay, Integer payday, String anchor, Integer workDays, Long expected) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    pay_anchor_date, work_days, expected_monthly_income, target_savings) VALUES (?, 5000000, ?, ?, ?, ?, ?, ?, ?, 0)""",
                u, LocalDate.parse("2019-10-15"), cycle, pay, payday, anchor == null ? null : LocalDate.parse(anchor), workDays,
                expected);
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

    /** 실제 데이터 불변 비교: 프로필·version·users(ledger·analysis 버전)·거래·스냅샷·알림·Outbox·업로드 */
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

    /** 런웨이 응답의 새 필드 (V7): incomeBasis는 항상 CONFIRMED, 예상 순현금흐름 = 예상 소득 − 장기 월 지출 (없으면 null) */
    private static void assertExpected(JsonNode r, Long expected) {
        assertThat(r.get("incomeBasis").asString()).isEqualTo("CONFIRMED");
        if (expected == null) {
            assertThat(r.get("expectedMonthlyIncome").isNull()).isTrue();
            assertThat(r.get("expectedNetCashflow").isNull()).isTrue();
        } else {
            assertThat(r.get("expectedMonthlyIncome").asLong()).isEqualTo(expected);
            assertThat(r.get("expectedNetCashflow").asLong()).isEqualTo(expected - r.get("longTermMonthlyExpense").asLong());
        }
    }

    /** 확정 계산 필드만 (예상 소득 참고값 제외) */
    private static JsonNode confirmedPart(JsonNode r) {
        tools.jackson.databind.node.ObjectNode copy = (tools.jackson.databind.node.ObjectNode) r.deepCopy();
        RUNWAY_ONLY.forEach(copy::remove);
        return copy;
    }

    // ================================================================== 런웨이 조회 (§5.2)

    @Test
    void irregularRunwayUsesOnlyConfirmedIncomeAndShowsTheExpectedReference() {
        Login irr = user("x12-irr@example.com", "IRREGULAR", 0, null, null, null, 9_000_000L);
        Login none = user("x12-none@example.com", "NONE", 0, null, null, null, null);
        Login empty = user("x12-irr-null@example.com", "IRREGULAR", 0, null, null, null, null);
        Login zero = user("x12-irr-zero@example.com", "IRREGULAR", 0, null, null, null, 0L);
        Login monthly = user("x12-monthly@example.com", "MONTHLY", 3_000_000, 25, null, null, null);

        JsonNode r = ok(get(RUNWAY, "Authorization", bearer(irr.token())));
        assertThat(r.get("monthlyIncome").asLong()).isZero();
        assertThat(r.get("netCashflow").asLong()).isEqualTo(-r.get("longTermMonthlyExpense").asLong());
        assertThat(r.get("status").asString()).isEqualTo("DEPLETING");   // 예상 순현금흐름이 양수여도 확정 상태 그대로
        assertExpected(r, 9_000_000L);
        assertThat(r.get("expectedNetCashflow").asLong()).isPositive();
        // 같은 데이터의 NONE과 확정 계산 결과가 같다 (예상 소득은 미래 입금이 아니다)
        JsonNode n = ok(get(RUNWAY, "Authorization", bearer(none.token())));
        assertExpected(n, null);
        assertThat(confirmedPart(r)).isEqualTo(confirmedPart(n));

        assertExpected(ok(get(RUNWAY, "Authorization", bearer(empty.token()))), null);
        JsonNode z = ok(get(RUNWAY, "Authorization", bearer(zero.token())));
        assertExpected(z, 0L);
        assertThat(z.get("expectedNetCashflow").asLong()).isEqualTo(-z.get("longTermMonthlyExpense").asLong());
        JsonNode m = ok(get(RUNWAY, "Authorization", bearer(monthly.token())));
        assertExpected(m, null);
        assertThat(m.get("monthlyIncome").asLong()).isEqualTo(3_000_000);
    }

    // ================================================================== 런웨이 가정 시뮬레이션 (§5.3, V6)

    @Test
    void runwayAssumptionsHandleExpectedIncomeWithoutStoringAnything() {
        Login irr = user("x12-sim-irr@example.com", "IRREGULAR", 0, null, null, null, 500_000L);
        Login monthly = user("x12-sim-monthly@example.com", "MONTHLY", 3_000_000, 25, null, null, null);
        String before = dump();

        assertExpected(ok(call(irr, RUNWAY_SIM, "{}")), 500_000L);                                    // 생략 = 저장값
        assertExpected(ok(call(irr, RUNWAY_SIM, "{\"expectedMonthlyIncome\":null}")), null);          // 입력 안 함
        assertExpected(ok(call(irr, RUNWAY_SIM, "{\"expectedMonthlyIncome\":0}")), 0L);               // 0원 명시
        assertExpected(ok(call(irr, RUNWAY_SIM, "{\"expectedMonthlyIncome\":999999999999}")), 999_999_999_999L);
        JsonNode toMonthly = ok(call(irr, RUNWAY_SIM, "{\"payCycle\":\"MONTHLY\",\"payday\":25,\"payAmount\":1000000}"));
        assertThat(toMonthly.get("monthlyIncome").asLong()).isEqualTo(1_000_000);
        assertExpected(toMonthly, null);                                                               // 상속하지 않는다
        bad(call(irr, RUNWAY_SIM, "{\"payCycle\":\"NONE\",\"expectedMonthlyIncome\":1}"), "expectedMonthlyIncome",
                "must be null when payCycle is NONE");
        bad(call(irr, RUNWAY_SIM, "{\"payAmount\":1}"), "payAmount", "must be 0 when payCycle is IRREGULAR");
        bad(call(irr, RUNWAY_SIM, "{\"payday\":25}"), "payday", "must be null when payCycle is IRREGULAR");
        bad(call(irr, RUNWAY_SIM, "{\"expectedMonthlyIncome\":-1}"), "expectedMonthlyIncome",
                "must be an integer between 0 and 999999999999");
        bad(call(irr, RUNWAY_SIM, "{\"expectedMonthlyIncome\":\"1\"}"), "expectedMonthlyIncome",
                "must be an integer between 0 and 999999999999");

        JsonNode toIrr = ok(call(monthly, RUNWAY_SIM, "{\"payCycle\":\"IRREGULAR\"}"));   // 저장 금액 3,000,000을 버림
        assertThat(toIrr.get("monthlyIncome").asLong()).isZero();
        assertExpected(toIrr, null);                                                       // 임의로 만들지 않는다
        assertExpected(ok(call(monthly, RUNWAY_SIM, "{\"payCycle\":\"IRREGULAR\",\"expectedMonthlyIncome\":700000}")), 700_000L);
        assertExpected(ok(call(monthly, RUNWAY_SIM, "{}")), null);
        bad(call(monthly, RUNWAY_SIM, "{\"expectedMonthlyIncome\":5}"), "expectedMonthlyIncome",
                "must be null when payCycle is MONTHLY");
        bad(call(monthly, RUNWAY_SIM, "{\"payCycle\":\"IRREGULAR\",\"payAmount\":1}"), "payAmount",
                "must be 0 when payCycle is IRREGULAR");
        assertThat(dump()).isEqualTo(before);
    }

    // ================================================================== 소득 시뮬레이션 유형 전환 (§5.4, V1~V5)

    @Test
    void monthlyIncomeSwitchesTypesWithReverseConversion() {
        Login l = user("x12-switch-monthly@example.com", "MONTHLY", 3_000_000, 25, null, null, null);
        String before = dump();
        String[][] cases = {   // {요청, P, E}
                {"\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2019-09-27\"", "692307", "2999997"},
                {"\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\"", "1384615", "2999999"},
                {"\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"TUE\",\"WED\",\"THU\",\"FRI\"]", "138461", "2999988"},
                {"\"payCycle\":\"DAILY\",\"workDays\":[\"FRI\",\"MON\",\"WED\"]", "230769", "2999997"}};
        for (String[] c : cases) {
            JsonNode r = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":3000000," + c[0] + "}"));
            assertThat(r.get("currentMonthlyIncome").asLong()).isEqualTo(3_000_000);
            assertThat(r.get("simulatedPayAmount").asLong()).as(c[0]).isEqualTo(Long.parseLong(c[1]));
            assertThat(r.get("effectiveMonthlyIncome").asLong()).as(c[0]).isEqualTo(Long.parseLong(c[2]));
            assertThat(r.get("changeType").asString()).isEqualTo("DECREASE");          // N이 아니라 E 기준
            assertThat(r.get("incomeChange").asLong()).isEqualTo(Long.parseLong(c[2]) - 3_000_000);
            assertThat(r.get("newRunway").get("monthlyIncome").asLong()).isEqualTo(Long.parseLong(c[2]));
            assertThat(r.get("expectedMonthlyIncome").isNull()).isTrue();
            RUNWAY_ONLY.forEach(f -> assertThat(r.get("newRunway").has(f)).as(f).isFalse());
        }
        JsonNode payday = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":3000000,\"payday\":10}"));   // 같은 유형 일정 변경
        assertThat(payday.get("simulatedPayAmount").asLong()).isEqualTo(3_000_000);
        assertThat(payday.get("changeType").asString()).isEqualTo("UNCHANGED");

        JsonNode irregular = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":3000000,\"payCycle\":\"IRREGULAR\"}"));
        assertThat(irregular.get("effectiveMonthlyIncome").asLong()).isZero();
        assertThat(irregular.get("simulatedPayAmount").asLong()).isZero();
        assertThat(irregular.get("changeType").asString()).isEqualTo("STOPPED");
        assertThat(irregular.get("extraMonthlyBudget").asLong()).isZero();
        assertThat(irregular.get("expectedMonthlyIncome").asLong()).isEqualTo(3_000_000);   // 참고값 (V1)
        assertThat(irregular.get("newRunway").get("monthlyIncome").asLong()).isZero();

        JsonNode none = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":0,\"payCycle\":\"NONE\"}"));
        assertThat(none.get("changeType").asString()).isEqualTo("STOPPED");
        JsonNode e = bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"NONE\"}"), "requestedMonthlyIncome",
                "must be 0 when payCycle is NONE");                                                     // V5
        assertThat(e.get("message").asString()).isEqualTo("지급 주기가 정기 소득 없음이면 변경할 월 소득을 0으로 입력해 주세요.");

        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"WEEKLY\"}"), "payAnchorDate",
                "is required when payCycle changes");
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"workDays\":[\"MON\"]}"), "workDays",
                "must be null when payCycle is MONTHLY");
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payday\":null}"), "payday", "must not be null for this payCycle");
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"IRREGULAR\",\"payday\":25}"), "payday",
                "must be null when payCycle is IRREGULAR");
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"DAILY\",\"workDays\":[]}"), "workDays",
                "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN");
        assertThat(dump()).isEqualTo(before);
    }

    /** V2: 같은 유형·실제 지급 일정이 같을 때만 N = C이면 회당 금액 유지 (anchor 주기 배수 이동·음수 차이 포함) */
    @Test
    void weeklyKeepsThePayOnlyForTheSameActualSchedule() {
        Login l = user("x12-switch-weekly@example.com", "WEEKLY", 100_000, null, "2019-09-27", null, null);
        String before = dump();
        for (String anchor : new String[] {"2019-09-27", "2019-10-04", "2019-09-20", "2019-01-04"}) {
            JsonNode r = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":433333,\"payAnchorDate\":\"" + anchor + "\"}"));
            assertThat(r.get("simulatedPayAmount").asLong()).as(anchor).isEqualTo(100_000);
            assertThat(r.get("changeType").asString()).isEqualTo("UNCHANGED");
        }
        JsonNode shifted = ok(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":433333,\"payAnchorDate\":\"2019-09-28\"}"));
        assertThat(shifted.get("simulatedPayAmount").asLong()).isEqualTo(99_999);
        assertThat(shifted.get("effectiveMonthlyIncome").asLong()).isEqualTo(433_329);
        assertThat(shifted.get("changeType").asString()).isEqualTo("DECREASE");
        JsonNode bi = ok(call(l, INCOME_SIM,
                "{\"requestedMonthlyIncome\":433333,\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-09-27\"}"));
        assertThat(bi.get("simulatedPayAmount").asLong()).isEqualTo(199_999);
        assertThat(bi.get("effectiveMonthlyIncome").asLong()).isEqualTo(433_331);
        bad(call(l, INCOME_SIM, "{\"requestedMonthlyIncome\":433333,\"payCycle\":\"BIWEEKLY\"}"), "payAnchorDate",
                "is required when payCycle changes");   // 유형을 바꾸면 anchor를 물려받지 않는다
        assertThat(dump()).isEqualTo(before);
    }

    /** V4: 현재 NONE·IRREGULAR에서 소득 유형 없이 0보다 큰 월 소득 → payCycle 400. 유형을 주면 전환 계산 */
    @Test
    void noScheduleProfilesNeedAPayTypeForPositiveIncome() {
        Login irr = user("x12-v4-irr@example.com", "IRREGULAR", 0, null, null, null, 1_000_000L);
        Login none = user("x12-v4-none@example.com", "NONE", 0, null, null, null, null);
        String before = dump();

        JsonNode e = bad(call(irr, INCOME_SIM, "{\"requestedMonthlyIncome\":1}"), "payCycle",
                "must be provided when current payCycle is IRREGULAR and requestedMonthlyIncome is greater than 0");
        assertThat(e.get("message").asString()).isEqualTo("변경할 소득 유형을 함께 입력해 주세요.");
        JsonNode n = bad(call(none, INCOME_SIM, "{\"requestedMonthlyIncome\":1}"), "payCycle",
                "must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0");   // 기존 reason
        assertThat(n.get("message").asString()).isEqualTo("변경할 소득 유형을 함께 입력해 주세요.");

        JsonNode zero = ok(call(irr, INCOME_SIM, "{\"requestedMonthlyIncome\":0}"));   // 기존 N = 0 정상 계약
        assertThat(zero.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(zero.get("expectedMonthlyIncome").asLong()).isZero();
        JsonNode keep = ok(call(irr, INCOME_SIM, "{\"requestedMonthlyIncome\":1500000,\"payCycle\":\"IRREGULAR\"}"));
        assertThat(keep.get("effectiveMonthlyIncome").asLong()).isZero();
        assertThat(keep.get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(keep.get("expectedMonthlyIncome").asLong()).isEqualTo(1_500_000);
        JsonNode toWeekly = ok(call(irr, INCOME_SIM,
                "{\"requestedMonthlyIncome\":3000000,\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2019-09-27\"}"));
        assertThat(toWeekly.get("currentMonthlyIncome").asLong()).isZero();
        assertThat(toWeekly.get("simulatedPayAmount").asLong()).isEqualTo(692_307);
        assertThat(toWeekly.get("effectiveMonthlyIncome").asLong()).isEqualTo(2_999_997);
        assertThat(toWeekly.get("changeType").asString()).isEqualTo("INCREASE");
        assertThat(toWeekly.get("expectedMonthlyIncome").isNull()).isTrue();

        JsonNode fromNone = ok(call(none, INCOME_SIM, "{\"requestedMonthlyIncome\":2500000,\"payCycle\":\"MONTHLY\",\"payday\":25}"));
        assertThat(fromNone.get("effectiveMonthlyIncome").asLong()).isEqualTo(2_500_000);
        assertThat(fromNone.get("changeType").asString()).isEqualTo("INCREASE");
        assertThat(ok(call(none, INCOME_SIM, "{\"requestedMonthlyIncome\":0}")).get("changeType").asString()).isEqualTo("UNCHANGED");
        assertThat(dump()).isEqualTo(before);
    }
}
