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
 * PX X12 소득 유형 전환 대표 HTTP 검증 (API §5.4, SPEC §10.9 R24, 2026-12-14 필수 검증 보완 승인) — 실제 HTTP + 테스트 전용 DB +
 * WireMock 가짜 예측기(가짜 fixture만). 6×6 전체 조합의 계산은 {@code IncomeTypeSwitchMatrixX12UnitTest}가 맡고, 여기서는 현재 유형
 * 여섯 종류(MONTHLY는 {@code IrregularIncomeSimulationX12IntegrationTest})와 대상 유형 여섯 종류가 모두 실제 API 전환에 들어가도록
 * 대표 조합을 고른다: BIWEEKLY → DAILY·NONE, WEEKLY → MONTHLY·IRREGULAR, DAILY → BIWEEKLY·IRREGULAR, NONE → WEEKLY,
 * IRREGULAR → DAILY·NONE. 회당 금액은 6×6 독립 계산과 같은 값(현재 BIWEEKLY 1,400,000·WEEKLY 700,000 → C 3,033,333, DAILY
 * 150,000·월~금 → C 3,250,000, N = 2,600,001 → MONTHLY P 2,600,001 / BIWEEKLY P 1,200,000·E 2,600,000 / WEEKLY P 600,000·
 * E 2,600,000 / DAILY 월·수·금 P 200,000·E 2,600,000, 대상 IRREGULAR E = 0·참고값 N)이다. 실제 지급 일정 반영은 같은 유형·일정·
 * 회당 금액의 런웨이 가정 시뮬레이션(§5.3)과 월말 잔액이 같은지로 확인한다. 모든 요청 전후 DB 전체와 프로필 ETag가 같아야 한다.
 */
@Import(MutableClock.Config.class)
class IncomeTypeSwitchMatrixX12IntegrationTest extends HttpApiTest {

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

    private static final List<String> RUNWAY_FIELDS = List.of("status", "monthlyIncome", "longTermMonthlyExpense",
            "netCashflow", "startDate", "depletionDate", "depletionMonth", "depletesBeyondHorizon", "shortageDate",
            "minBalance", "recoveryDate", "runwayDays", "runwayMonths", "monthlyBalances");
    private static final String PROFILE = "/api/v1/me/financial-profile";
    private static final int MON_FRI = 31;

    private String etag(Login l) {
        Res r = get(PROFILE, "Authorization", bearer(l.token()));
        assertThat(r.status()).isEqualTo(200);
        return r.header("ETag");
    }

    /** 응답 계약: 대상 유형 결과와 newRunway 기존 구조(새 필드 3개 없음) */
    private JsonNode sim(Login l, String body, long n, long c, long p, long e, Long ref, String changeType) {
        JsonNode r = ok(call(l, INCOME_SIM, body));
        assertThat(r.get("requestedMonthlyIncome").asLong()).as(body).isEqualTo(n);
        assertThat(r.get("currentMonthlyIncome").asLong()).as(body).isEqualTo(c);
        assertThat(r.get("simulatedPayAmount").asLong()).as(body).isEqualTo(p);
        assertThat(r.get("effectiveMonthlyIncome").asLong()).as(body).isEqualTo(e);
        assertThat(r.get("changeType").asString()).as(body).isEqualTo(changeType);
        assertThat(r.get("incomeChange").asLong()).as(body).isEqualTo(e - c);
        if (ref == null) {
            assertThat(r.get("expectedMonthlyIncome").isNull()).as(body).isTrue();
        } else {
            assertThat(r.get("expectedMonthlyIncome").asLong()).as(body).isEqualTo(ref);
        }
        JsonNode runway = r.get("newRunway");
        List<String> names = new java.util.ArrayList<>();
        runway.propertyNames().forEach(names::add);
        assertThat(names).as(body).containsExactlyInAnyOrderElementsOf(RUNWAY_FIELDS);
        assertThat(runway.get("monthlyIncome").asLong()).isEqualTo(e);
        assertThat(runway.get("monthlyBalances")).hasSize(60);
        return r;
    }

    /** 같은 유형·일정·회당 금액의 런웨이 가정 시뮬레이션과 월말 잔액·상태가 같다 = 대상 일정으로 실제 지급했다 */
    private void sameAsRunway(Login l, JsonNode sim, String runwayBody) {
        JsonNode runway = ok(call(l, RUNWAY_SIM, runwayBody));
        assertThat(sim.get("newRunway").get("monthlyBalances")).as(runwayBody).isEqualTo(runway.get("monthlyBalances"));
        assertThat(sim.get("newRunway").get("status")).as(runwayBody).isEqualTo(runway.get("status"));
        assertThat(sim.get("newRunway").get("minBalance")).as(runwayBody).isEqualTo(runway.get("minBalance"));
    }

    // ================================================================== 정상 전환 (현재 유형별)

    @Test
    void biweeklySwitchesToDailyAndNone() {
        Login l = user("x12-mx-biweekly@example.com", "BIWEEKLY", 1_400_000, null, "2019-09-27", null, null);
        String before = dump();
        String etag = etag(l);
        JsonNode daily = sim(l, "{\"requestedMonthlyIncome\":2600001,\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"WED\",\"FRI\"]}",
                2_600_001, 3_033_333, 200_000, 2_600_000, null, "DECREASE");
        sameAsRunway(l, daily, "{\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"WED\",\"FRI\"],\"payAmount\":200000}");
        JsonNode none = sim(l, "{\"requestedMonthlyIncome\":0,\"payCycle\":\"NONE\"}", 0, 3_033_333, 0, 0, null, "STOPPED");
        sameAsRunway(l, none, "{\"payCycle\":\"NONE\"}");
        // 같은 유형·같은 일정·N = C: 회당 금액 유지 (anchor 14일 배수 이동도 같은 일정)
        sim(l, "{\"requestedMonthlyIncome\":3033333,\"payAnchorDate\":\"2019-10-11\"}", 3_033_333, 3_033_333, 1_400_000,
                3_033_333, null, "UNCHANGED");
        assertThat(etag(l)).isEqualTo(etag);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void weeklySwitchesToMonthlyAndIrregular() {
        Login l = user("x12-mx-weekly@example.com", "WEEKLY", 700_000, null, "2019-09-27", null, null);
        String before = dump();
        String etag = etag(l);
        JsonNode monthly = sim(l, "{\"requestedMonthlyIncome\":2600001,\"payCycle\":\"MONTHLY\",\"payday\":10}",
                2_600_001, 3_033_333, 2_600_001, 2_600_001, null, "DECREASE");
        sameAsRunway(l, monthly, "{\"payCycle\":\"MONTHLY\",\"payday\":10,\"payAmount\":2600001}");
        JsonNode irregular = sim(l, "{\"requestedMonthlyIncome\":2500000,\"payCycle\":\"IRREGULAR\"}", 2_500_000, 3_033_333, 0, 0,
                2_500_000L, "STOPPED");
        assertThat(irregular.get("extraMonthlyBudget").asLong()).isZero();
        // 예상 소득은 지급 이벤트가 아니다: 대상 IRREGULAR의 새 런웨이 = 대상 NONE의 새 런웨이
        sameAsRunway(l, irregular, "{\"payCycle\":\"NONE\"}");
        sameAsRunway(l, irregular, "{\"payCycle\":\"IRREGULAR\",\"expectedMonthlyIncome\":2500000}");
        assertThat(etag(l)).isEqualTo(etag);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void dailySwitchesToBiweeklyAndIrregularAndKeepsThePayForTheSameWorkDays() {
        Login l = user("x12-mx-daily@example.com", "DAILY", 150_000, null, null, MON_FRI, null);
        String before = dump();
        String etag = etag(l);
        JsonNode bi = sim(l, "{\"requestedMonthlyIncome\":2600001,\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-10-04\"}",
                2_600_001, 3_250_000, 1_200_000, 2_600_000, null, "DECREASE");
        sameAsRunway(l, bi, "{\"payCycle\":\"BIWEEKLY\",\"payAnchorDate\":\"2019-10-04\",\"payAmount\":1200000}");
        sim(l, "{\"requestedMonthlyIncome\":2500000,\"payCycle\":\"IRREGULAR\"}", 2_500_000, 3_250_000, 0, 0, 2_500_000L,
                "STOPPED");
        // 같은 유형: 생략 = 저장된 근무 요일, 순서만 다른 같은 집합도 같은 일정 → 회당 금액 유지
        sim(l, "{\"requestedMonthlyIncome\":3250000,\"payCycle\":\"DAILY\"}", 3_250_000, 3_250_000, 150_000, 3_250_000, null,
                "UNCHANGED");
        sim(l, "{\"requestedMonthlyIncome\":3250000,\"workDays\":[\"FRI\",\"THU\",\"WED\",\"TUE\",\"MON\"]}", 3_250_000,
                3_250_000, 150_000, 3_250_000, null, "UNCHANGED");
        // 같은 N = C라도 근무 요일이 바뀌면 역산 (월·수·금 k = 3: ⌊3,250,000 × 12 ÷ 156⌋ = 250,000)
        sim(l, "{\"requestedMonthlyIncome\":3250000,\"workDays\":[\"MON\",\"WED\",\"FRI\"]}", 3_250_000, 3_250_000, 250_000,
                3_250_000, null, "UNCHANGED");
        assertThat(etag(l)).isEqualTo(etag);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void noneAndIrregularSwitchToRegularTypesWithTheTargetSchedule() {
        Login none = user("x12-mx-none@example.com", "NONE", 0, null, null, null, null);
        Login irr = user("x12-mx-irr@example.com", "IRREGULAR", 0, null, null, null, 1_000_000L);
        String before = dump();
        String noneTag = etag(none);
        String irrTag = etag(irr);
        JsonNode weekly = sim(none, "{\"requestedMonthlyIncome\":2600001,\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2019-10-05\"}",
                2_600_001, 0, 600_000, 2_600_000, null, "INCREASE");
        sameAsRunway(none, weekly, "{\"payCycle\":\"WEEKLY\",\"payAnchorDate\":\"2019-10-05\",\"payAmount\":600000}");
        JsonNode daily = sim(irr, "{\"requestedMonthlyIncome\":2600001,\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"WED\",\"FRI\"]}",
                2_600_001, 0, 200_000, 2_600_000, null, "INCREASE");
        sameAsRunway(irr, daily, "{\"payCycle\":\"DAILY\",\"workDays\":[\"MON\",\"WED\",\"FRI\"],\"payAmount\":200000}");
        JsonNode toNone = sim(irr, "{\"requestedMonthlyIncome\":0,\"payCycle\":\"NONE\"}", 0, 0, 0, 0, null, "UNCHANGED");
        sameAsRunway(irr, toNone, "{\"payCycle\":\"NONE\"}");
        assertThat(etag(none)).isEqualTo(noneTag);
        assertThat(etag(irr)).isEqualTo(irrTag);
        assertThat(dump()).isEqualTo(before);
    }

    // ================================================================== 잘못된 전환 요청 (현재 유형별, 데이터 불변)

    @Test
    void invalidSwitchRequestsFromEverySourceTypeAreRejectedWithoutChanges() {
        Login bi = user("x12-mx-err-bi@example.com", "BIWEEKLY", 1_400_000, null, "2019-09-27", null, null);
        Login wk = user("x12-mx-err-wk@example.com", "WEEKLY", 700_000, null, "2019-09-27", null, null);
        Login dy = user("x12-mx-err-dy@example.com", "DAILY", 150_000, null, null, MON_FRI, null);
        Login no = user("x12-mx-err-none@example.com", "NONE", 0, null, null, null, null);
        Login ir = user("x12-mx-err-irr@example.com", "IRREGULAR", 0, null, null, null, 500_000L);
        String before = dump();
        List<String> tags = List.of(etag(bi), etag(wk), etag(dy), etag(no), etag(ir));

        // 대상 유형의 필수 일정 누락 (유형을 바꾸면 저장 일정을 물려받지 않는다)
        bad(call(wk, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"MONTHLY\"}"), "payday",
                "is required when payCycle changes");
        bad(call(dy, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"BIWEEKLY\"}"), "payAnchorDate",
                "is required when payCycle changes");
        bad(call(bi, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"WEEKLY\"}"), "payAnchorDate",
                "is required when payCycle changes");
        bad(call(no, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"DAILY\"}"), "workDays",
                "is required when payCycle changes");
        // 대상 NONE의 양수 월 소득, 대상 IRREGULAR의 금지 일정 필드
        JsonNode none = bad(call(dy, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"NONE\"}"), "requestedMonthlyIncome",
                "must be 0 when payCycle is NONE");
        assertThat(none.get("message").asString()).isEqualTo("지급 주기가 정기 소득 없음이면 변경할 월 소득을 0으로 입력해 주세요.");
        bad(call(bi, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"IRREGULAR\",\"payAnchorDate\":\"2019-09-27\"}"),
                "payAnchorDate", "must be null when payCycle is IRREGULAR");
        bad(call(dy, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"IRREGULAR\",\"workDays\":[\"MON\"]}"),
                "workDays", "must be null when payCycle is IRREGULAR");
        // 현재 NONE·IRREGULAR에서 유형 없이 양수 소득
        JsonNode noType = bad(call(no, INCOME_SIM, "{\"requestedMonthlyIncome\":1}"), "payCycle",
                "must be provided when current payCycle is NONE and requestedMonthlyIncome is greater than 0");
        assertThat(noType.get("message").asString()).isEqualTo("변경할 소득 유형을 함께 입력해 주세요.");
        bad(call(ir, INCOME_SIM, "{\"requestedMonthlyIncome\":1}"), "payCycle",
                "must be provided when current payCycle is IRREGULAR and requestedMonthlyIncome is greater than 0");
        // 대상 유형과 상충하는 일정 필드
        bad(call(wk, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"DAILY\",\"workDays\":[\"MON\"],\"payAnchorDate\":\"2019-09-27\"}"),
                "payAnchorDate", "must be null when payCycle is DAILY");
        bad(call(dy, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"MONTHLY\",\"payday\":10,\"workDays\":[\"MON\"]}"),
                "workDays", "must be null when payCycle is MONTHLY");
        // 명시적 null (생략은 저장값, 위 정상 전환 테스트)
        bad(call(bi, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payAnchorDate\":null}"), "payAnchorDate",
                "must not be null for this payCycle");
        bad(call(dy, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"workDays\":null}"), "workDays",
                "must not be null for this payCycle");
        bad(call(no, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":null}"), "payCycle", "must not be null");
        // 잘못된 workDays
        bad(call(wk, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"DAILY\",\"workDays\":[\"mon\"]}"), "workDays",
                "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN");
        bad(call(ir, INCOME_SIM, "{\"requestedMonthlyIncome\":1,\"payCycle\":\"DAILY\",\"workDays\":\"MON\"}"), "workDays",
                "invalid value");
        // 엄격 DTO: 알 수 없는 필드·소득 시뮬레이션에 없는 필드
        bad(call(ir, INCOME_SIM, "{\"requestedMonthlyIncome\":0,\"expectedMonthlyIncome\":1}"), "expectedMonthlyIncome",
                "unknown or not allowed field");
        bad(call(bi, INCOME_SIM, "{\"requestedMonthlyIncome\":0,\"payAmount\":1}"), "payAmount", "unknown or not allowed field");
        bad(call(wk, INCOME_SIM, "{\"requestedMonthlyIncome\":0,\"currentBalance\":1}"), "currentBalance",
                "unknown or not allowed field");

        assertThat(List.of(etag(bi), etag(wk), etag(dy), etag(no), etag(ir))).isEqualTo(tags);
        assertThat(dump()).isEqualTo(before);
    }
}
