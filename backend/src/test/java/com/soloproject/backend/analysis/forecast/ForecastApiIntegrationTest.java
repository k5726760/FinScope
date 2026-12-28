package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
 * P6-2 {@code GET /api/v1/me/forecast} — 실제 HTTP(내장 서버·JWT·필터) + 테스트 전용 DB + WireMock 가짜 예측기.
 * 컨텍스트의 실제 {@link ForecastProvider}·{@link HttpAnalyticsClient} 빈을 그대로 쓰고 주소·토큰만 WireMock(127.0.0.1 동적 포트,
 * 실행마다 만든 가짜 토큰)으로 바꾼다. 실제 FastAPI는 부르지 않는다(가짜 응답은 {@link ForecastOracle} 계산값).
 */
@Import(MutableClock.Config.class)
class ForecastApiIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/forecast";
    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");   // KST 2026-11-26 12:00:00
    private static final int MAX_TX = 8;                                         // 입력 한도 폴백 시험용 (이 클래스만)
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();

    /** 공개 응답의 전체 필드 (API §5.1). 값이 null이어도 키는 있어야 한다 */
    private static final List<String> FIELDS = List.of("asOfDate", "targetMonth", "resultTargetMonth", "snapshotMonth",
            "dataAsOfDate", "basisStart", "basisEnd", "observedDays", "coverageRatio", "predictedMonthlyExpense",
            "resultPredictedMonthlyExpense", "longTermMonthlyExpense", "fixedBreakdownAvailable", "fixedMonthlyTotal",
            "fixedSchedule", "dailyAverageScope", "variableDailyAverage", "totalDailyAverage", "anomalyTotal",
            "lowConfidence", "source", "fallbackReason", "degraded", "analysisIntegrity", "forecastRefreshFailed",
            "generatedAt", "computedAt", "staleBalance");

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1").extensions(FAKE));
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + UUID.randomUUID());
        registry.add("app.analytics.retry.wait-duration", () -> "10ms");
        registry.add("app.analysis.forecast.max-transactions-per-request", () -> MAX_TX);
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop();
    }

    @Autowired private MutableClock clock;
    @Autowired private HttpAnalyticsClient analyticsClient;

    /** HTTP를 받는 순간 관찰한 값 (DB 세션 상태) */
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
        analyticsClient.circuitBreaker().reset();
    }

    // ------------------------------------------------------------------ data (가짜 fixture만)

    private record Login(long userId, String token) {
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return new Login(id, token);
    }

    private void profile(long u, String asOf) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, ?, 'MONTHLY', 3000000, 25, 0)""", u, LocalDate.parse(asOf));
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
                anomaly ? new java.math.BigDecimal("3.100") : null, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 기준일 2019-10-15, 수집 07~09, 고정비·변동비·이상 지출·미분류 각 1건 이상 (5건) */
    private Login basicUser(String email) {
        Login l = login(email);
        profile(l.userId(), "2019-10-15");
        coverage(l.userId(), "2019-07-01", "2019-09-30");
        row(l.userId(), "2019-07-05", "Rent", 500_000, "FIXED", false);
        row(l.userId(), "2019-09-05", "Rent", 520_000, "FIXED", false);
        row(l.userId(), "2019-08-10", "Food", 12_345, "VARIABLE", false);
        row(l.userId(), "2019-08-11", "Party", 900_000, "VARIABLE", true);
        row(l.userId(), "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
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

    /** 조회가 바꿀 수 있는 모든 테이블의 행 전체 (조회 부작용 검사) */
    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "outbox_recoveries", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    private Res forecast(Login l, String... extraHeaders) {
        List<String> h = new ArrayList<>(List.of("Authorization", bearer(l.token())));
        h.addAll(List.of(extraHeaders));
        return get(PATH, h.toArray(String[]::new));
    }

    private static void assertAllFieldsPresent(JsonNode body) {
        assertThat(body.propertyNames()).containsExactlyInAnyOrderElementsOf(FIELDS);
    }

    private static void assertError(Res res, int status, String code) {
        assertThat(res.status()).isEqualTo(status);
        JsonNode body = res.json();
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.propertyNames()).contains("code", "message", "timestamp", "traceId");
        assertThat(res.body()).doesNotContain("Exception", "at com.", "SELECT", "fake-token");
    }

    // ================================================================== 정상·형식

    @Test
    void analyticsResultReturnsTheFullContractWithoutSideEffectsOrOpenTransactions() {
        Login l = basicUser("ok@example.com");
        String before = dump();

        Res res = forecast(l, "X-Request-Id", "trace-forecast-ok");

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.header("X-Request-Id")).isEqualTo("trace-forecast-ok");
        assertThat(res.header("Retry-After")).isNull();
        JsonNode b = res.json();
        assertAllFieldsPresent(b);
        ForecastOracle.Expected e = ForecastTestSupport.expectedFrom(FAKE.requests.get(0));   // 가짜 예측기가 돌려준 값
        assertThat(b.get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(b.get("fallbackReason").isNull()).isTrue();
        assertThat(b.get("degraded").asBoolean()).isFalse();
        assertThat(b.get("asOfDate").asString()).isEqualTo("2019-10-15");
        assertThat(b.get("targetMonth").asString()).isEqualTo("2019-10");
        assertThat(b.get("resultTargetMonth").asString()).isEqualTo("2019-10");
        assertThat(b.get("snapshotMonth").isNull()).isTrue();
        assertThat(b.get("dataAsOfDate").asString()).isEqualTo("2019-10-15");
        assertThat(b.get("basisStart").asString()).isEqualTo("2019-07-01");
        assertThat(b.get("basisEnd").asString()).isEqualTo("2019-09-30");
        assertThat(b.get("predictedMonthlyExpense").isIntegralNumber()).isTrue();
        assertThat(b.get("predictedMonthlyExpense").asLong()).isEqualTo(e.predicted());
        assertThat(b.get("resultPredictedMonthlyExpense").asLong()).isEqualTo(e.predicted());
        assertThat(b.get("longTermMonthlyExpense").asLong()).isEqualTo(e.longTerm());
        assertThat(b.get("fixedBreakdownAvailable").asBoolean()).isTrue();
        assertThat(b.get("fixedMonthlyTotal").asLong()).isEqualTo(e.fixedTotal());
        assertThat(b.get("fixedSchedule").get(0).propertyNames()).containsExactly("name", "amount", "billingDay");
        assertThat(b.get("fixedSchedule").get(0).get("amount").asLong()).isEqualTo(520_000);
        assertThat(b.get("dailyAverageScope").asString()).isEqualTo("VARIABLE_ONLY");
        assertThat(b.get("variableDailyAverage").isString()).isTrue();               // 10진수 문자열
        assertThat(b.get("variableDailyAverage").asString()).isEqualTo(e.dailyAverage());
        assertThat(b.get("totalDailyAverage").isNull()).isTrue();
        assertThat(b.get("coverageRatio").isString()).isTrue();
        assertThat(b.get("coverageRatio").asString()).isEqualTo(e.coverage());
        assertThat(b.get("anomalyTotal").asLong()).isEqualTo(900_000);
        assertThat(b.get("analysisIntegrity").asString()).isEqualTo("OK");
        assertThat(b.get("forecastRefreshFailed").asBoolean()).isFalse();
        assertThat(b.get("generatedAt").isNull()).isTrue();
        assertThat(b.get("computedAt").asString()).isEqualTo("2026-11-26T12:00:00+09:00");
        assertThat(b.get("staleBalance").asBoolean()).isTrue();
        // 내부 버전·분석 엔진 정보는 나가지 않는다
        assertThat(res.body()).doesNotContain("ledger", "analyticsVersion", "rules-v4.1", "versionsMatch");

        assertThat(FAKE.calls.get()).isEqualTo(1);                                    // 상위 재호출 없음
        assertThat(idleInTxDuringHttp).containsExactly(0);                            // HTTP 중 열린 DB 트랜잭션 없음
        assertThat(dump()).isEqualTo(before);                                         // 조회 부작용 없음
    }

    @Test
    void realZeroExpenseIsAnOrdinaryResult() {
        Login l = login("zero@example.com");
        profile(l.userId(), "2019-10-15");
        coverage(l.userId(), "2019-07-01", "2019-09-30");
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.json();
        assertAllFieldsPresent(b);
        assertThat(b.get("predictedMonthlyExpense").asLong()).isZero();
        assertThat(b.get("fixedBreakdownAvailable").asBoolean()).isTrue();
        assertThat(b.get("fixedMonthlyTotal").isIntegralNumber()).isTrue();          // 고정비 없음 = 0 (null 아님)
        assertThat(b.get("fixedMonthlyTotal").asLong()).isZero();
        assertThat(b.get("fixedSchedule").isArray()).isTrue();
        assertThat(b.get("fixedSchedule")).isEmpty();
        assertThat(b.get("variableDailyAverage").asString()).isEqualTo("0.00");
    }

    // ================================================================== 인증·격리

    @Test
    void missingOrInvalidTokenIsUnauthorized() {
        assertError(get(PATH), 401, "UNAUTHORIZED");
        assertError(get(PATH, "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED");
        assertThat(FAKE.calls.get()).isZero();
    }

    @Test
    void eachUserSeesOnlyTheirOwnData() {
        Login a = basicUser("a@example.com");
        Login b = login("b@example.com");
        profile(b.userId(), "2019-10-15");
        coverage(b.userId(), "2019-07-01", "2019-09-30");
        row(b.userId(), "2019-08-01", "Coffee", 4_000, "VARIABLE", false);

        Res ra = forecast(a);
        Res rb = forecast(b);
        assertThat(ra.status()).isEqualTo(200);
        assertThat(rb.status()).isEqualTo(200);
        // 각 요청이 Analytics에 보낸 거래는 자기 것뿐 (a 5건, b 1건)
        assertThat(FAKE.requests).hasSize(2);
        assertThat(FAKE.requests.get(0).get("transactions")).hasSize(5);
        assertThat(FAKE.requests.get(1).get("transactions")).hasSize(1);
        assertThat(FAKE.requests.get(1).toString()).doesNotContain("Rent", "Party");
        assertThat(rb.json().get("fixedMonthlyTotal").asLong()).isZero();
        assertThat(rb.json().get("anomalyTotal").asLong()).isZero();

        Login c = login("c@example.com");                                              // 프로필 없는 다른 사용자
        assertError(forecast(c), 422, "PROFILE_REQUIRED");
    }

    // ================================================================== 업무 오류

    @Test
    void profileRequiredAndInsufficientDataAreUnprocessable() {
        Login l = login("p@example.com");
        assertError(forecast(l), 422, "PROFILE_REQUIRED");

        profile(l.userId(), "2019-10-15");
        coverage(l.userId(), "2019-09-01", "2019-09-29");                             // 관측 29일
        row(l.userId(), "2019-09-05", "Food", 1_000, "VARIABLE", false);
        Res insufficient = forecast(l);
        assertError(insufficient, 422, "INSUFFICIENT_TRANSACTION_DATA");
        assertThat(insufficient.json().get("message").asString())
                .isEqualTo("분석을 하려면 최소 30일의 거래 데이터가 필요합니다.");          // X13 오류 문구 1-5 (Core 관측 일수 경로)
        assertThat(FAKE.calls.get()).isZero();                                         // Analytics를 부르지 않는다
    }

    /** X13 오류 문구 1-5: Analytics 422(관측 30일 미만) 변환 경로도 같은 코드·문구이고, 저장·폴백·재시도가 없다 */
    @Test
    void analyticsInsufficientDataIsTheSame422WithTheThirtyDayMessage() {
        Login l = basicUser("analytics-422@example.com");
        FAKE.statusOverride = 422;
        FAKE.errorCode = "INSUFFICIENT_TRANSACTION_DATA";
        String before = dump();
        Res res = forecast(l);
        assertError(res, 422, "INSUFFICIENT_TRANSACTION_DATA");
        assertThat(res.json().get("message").asString()).isEqualTo("분석을 하려면 최소 30일의 거래 데이터가 필요합니다.");
        assertThat(res.json().has("errors")).isFalse();
        assertThat(FAKE.calls.get()).isEqualTo(1);                                     // 4xx는 재시도·폴백 안 함
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void amountOutsideTheSafeIntegerRangeIsUnprocessable() {
        Login l = basicUser("range@example.com");
        String before = dump();
        FAKE.mutate = r -> r.put("predicted_monthly_expense", 9_007_199_254_740_992L);   // 2^53
        Res res = forecast(l, "X-Request-Id", "trace-range");
        assertError(res, 422, "AMOUNT_OUT_OF_RANGE");
        assertThat(res.json().get("traceId").asString()).isEqualTo("trace-range");
        assertThat(res.header("X-Request-Id")).isEqualTo("trace-range");
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void pendingAnalysisIsServiceUnavailableWithoutRetryAfter() {
        Login l = basicUser("pending@example.com");
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', 'PENDING')""",
                UUID.randomUUID(), l.userId());
        String before = dump();
        Res res = forecast(l);
        assertError(res, 503, "ANALYSIS_IN_PROGRESS");
        assertThat(res.json().get("message").asString())
                .isEqualTo("거래 내역을 분석하고 있습니다.");   // X13: 분석 대기 응답 문구 고정(2026-12-18 P7-B 문구 확정으로 변경)
        assertThat(res.header("Retry-After")).isNull();
        assertThat(FAKE.calls.get()).isZero();                                         // 폴백·HTTP 없음
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void repeatedDataChangeIsConflictAfterExactlyTwoComputations() {
        Login l = basicUser("changed@example.com");
        FAKE.beforeRespond = n -> jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?",
                l.userId());
        assertError(forecast(l), 409, "DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(2);   // Provider 재계산 1회까지만. 상위 서비스 재호출 없음
    }

    @Test
    void permanentContractErrorIsInternalErrorWithoutDetails() {
        Login l = basicUser("contract@example.com");
        FAKE.statusOverride = 400;
        FAKE.errorCode = "INVALID_REQUEST";
        Res res = forecast(l);
        assertError(res, 500, "INTERNAL_ERROR");
        assertThat(res.json().get("message").asString()).isEqualTo("서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(FAKE.calls.get()).isEqualTo(1);                                     // 4xx는 재시도·폴백 안 함
    }

    // ================================================================== 폴백

    @Test
    void sameMonthSnapshotAfterRealServerErrors() {
        Login l = basicUser("snap@example.com");
        snapshot(l.userId(), "2019-10", "2019-10-10", T0.minus(1, ChronoUnit.DAYS));
        FAKE.failCalls = Set.of(1, 2);                                                 // 500 두 번(HTTP 재시도 포함) → 장애
        String before = dump();
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.json();
        assertAllFieldsPresent(b);
        assertThat(b.get("source").asString()).isEqualTo("SNAPSHOT");
        assertThat(b.get("fallbackReason").asString()).isEqualTo("ANALYTICS_OUTAGE");
        assertThat(b.get("degraded").asBoolean()).isTrue();
        assertThat(b.get("snapshotMonth").isNull()).isTrue();
        assertThat(b.get("asOfDate").asString()).isEqualTo("2019-10-15");
        assertThat(b.get("dataAsOfDate").asString()).isEqualTo("2019-10-10");         // 같은 달이어도 결과 기준일이 다르다
        assertThat(b.get("predictedMonthlyExpense").asLong()).isEqualTo(525_880);
        assertThat(b.get("resultPredictedMonthlyExpense").asLong()).isEqualTo(525_880);
        assertThat(b.get("variableDailyAverage").asString()).isEqualTo("189.67");
        assertThat(b.get("generatedAt").asString()).isEqualTo("2026-11-25T12:00:00+09:00");
        assertThat(b.get("computedAt").asString()).isEqualTo("2026-11-26T12:00:00+09:00");
        assertThat(FAKE.calls.get()).isEqualTo(2);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void previousMonthSnapshotDoesNotClaimTheRequestedMonth() {
        Login l = basicUser("prev@example.com");
        snapshot(l.userId(), "2019-09", "2019-09-20", T0.minus(2, ChronoUnit.DAYS));
        analyticsClient.circuitBreaker().transitionToOpenState();
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.json();
        assertAllFieldsPresent(b);
        assertThat(b.get("source").asString()).isEqualTo("SNAPSHOT");
        assertThat(b.get("targetMonth").asString()).isEqualTo("2019-10");
        assertThat(b.get("resultTargetMonth").asString()).isEqualTo("2019-09");
        assertThat(b.get("snapshotMonth").asString()).isEqualTo("2019-09");
        assertThat(b.get("predictedMonthlyExpense").isNull()).isTrue();
        assertThat(b.get("resultPredictedMonthlyExpense").asLong()).isEqualTo(525_880);
        assertThat(b.get("dataAsOfDate").asString()).isEqualTo("2019-09-20");
        assertThat(FAKE.calls.get()).isZero();                                         // 서킷 OPEN: HTTP 없음
    }

    @Test
    void simpleAverageReportsTotalExpenseAndUnknownFixedBreakdown() {
        Login l = basicUser("simple@example.com");
        analyticsClient.circuitBreaker().transitionToOpenState();
        String before = dump();
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.json();
        assertAllFieldsPresent(b);
        assertThat(b.get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(b.get("fallbackReason").asString()).isEqualTo("ANALYTICS_OUTAGE");
        assertThat(b.get("lowConfidence").asBoolean()).isTrue();
        assertThat(b.get("dailyAverageScope").asString()).isEqualTo("TOTAL_EXPENSE");
        assertThat(b.get("variableDailyAverage").isNull()).isTrue();
        assertThat(b.get("totalDailyAverage").isString()).isTrue();
        assertThat(b.get("fixedBreakdownAvailable").asBoolean()).isFalse();
        assertThat(b.get("fixedMonthlyTotal").isNull()).isTrue();                    // 구분 불가 = null (0 아님)
        assertThat(b.get("fixedSchedule")).isEmpty();
        assertThat(b.get("generatedAt").isNull()).isTrue();
        // 단순 평균: 적격 지출(이상 지출 제외) 500,000 + 520,000 + 12,345 + 5,000 = 1,037,345 ÷ 관측 92일
        // = 11,275.48… → "11275.49"(HALF_UP), 10월 31일 ⌈1,037,345 × 31 ÷ 92⌉ = ⌈349,540.16…⌉ = 349,541
        assertThat(b.get("totalDailyAverage").asString()).isEqualTo("11275.49");
        assertThat(b.get("predictedMonthlyExpense").asLong()).isEqualTo(349_541);
        assertThat(dump()).isEqualTo(before);
    }

    @Test
    void inputLimitFallsBackWithoutHttp() {
        Login l = basicUser("limit@example.com");
        for (int i = 1; i <= MAX_TX; i++) {                                            // 5 + 8 = 13건 > 한도 8
            row(l.userId(), "2019-08-" + (10 + i), "Item" + i, 1_000, "VARIABLE", false);
        }
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        assertThat(res.json().get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(res.json().get("fallbackReason").asString()).isEqualTo("INPUT_LIMIT");
        assertThat(FAKE.calls.get()).isZero();
    }

    // ================================================================== 품질 상태

    @Test
    void unresolvedAndRefreshFailureAreShownWithoutBlocking() {
        Login l = basicUser("quality@example.com");
        deadEvent(l.userId(), "AnomalyCheckRequested");                               // 미해결 분석 실패
        deadEvent(l.userId(), "ForecastRequested");                                   // 저장 예측 갱신 실패
        Res res = forecast(l);
        assertThat(res.status()).isEqualTo(200);
        JsonNode b = res.json();
        assertThat(b.get("source").asString()).isEqualTo("ANALYTICS");               // 실시간 분석은 성공
        assertThat(b.get("degraded").asBoolean()).isFalse();
        assertThat(b.get("analysisIntegrity").asString()).isEqualTo("UNRESOLVED");
        assertThat(b.get("forecastRefreshFailed").asBoolean()).isTrue();
    }

    @Test
    void staleBalanceFollowsTheThirtyFiveDayRule() {
        Login l = login("stale@example.com");
        // T0(KST 2026-11-26) − 35일 = 2026-10-22 → false, 하루 더 지나면 true
        profile(l.userId(), "2026-10-22");
        coverage(l.userId(), "2026-07-01", "2026-09-30");
        Res first = forecast(l);
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(first.json().get("staleBalance").asBoolean()).isFalse();
        clock.set(T0.plus(1, ChronoUnit.DAYS));   // JWT 검증도 앱 Clock을 쓰므로 하루 뒤에는 다시 로그인한다
        String token = postJson("/api/v1/auth/login", signupJson("stale@example.com", "Passw0rd!demo")).json()
                .get("accessToken").asString();
        Res next = forecast(new Login(l.userId(), token));
        assertThat(next.status()).as(next.body()).isEqualTo(200);
        assertThat(next.json().get("staleBalance").asBoolean()).isTrue();
    }
}
