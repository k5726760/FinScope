package com.soloproject.backend.spending;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;

/**
 * P7-B S1 {@code GET /api/v1/me/spending/summary}·S4 {@code GET /api/v1/me/spending/anomalies} — 실제 HTTP(JWT·필터) + 테스트 전용 DB.
 * 데이터는 직접 만든 가짜 행만 쓰고, 기대값은 행 금액을 손으로 더한 값이다(서비스 출력을 기대값으로 쓰지 않는다).
 * 오늘 = KST 2026-11-26.
 */
@Import(MutableClock.Config.class)
class SpendingApiP7BIntegrationTest extends HttpApiTest {

    private static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");   // KST 2026-11-26 12:00
    private static final String SUMMARY = "/api/v1/me/spending/summary";
    private static final String ANOMALIES = "/api/v1/me/spending/anomalies";
    private static final List<String> SUMMARY_FIELDS = List.of("period", "from", "to", "today", "totalSpent", "fixedSpent",
            "variableSpent", "unclassifiedSpent", "anomalySpent", "anomalyCount", "incomeTotal", "netAmount", "categories",
            "monthlyTrend", "observedDays", "periodDays", "analysisPending", "analysisIntegrity", "computedAt");
    private static final List<String> ITEM_FIELDS = List.of("transactionId", "transactedOn", "description", "category",
            "displayName", "amount", "baselineStatus", "baselineAverage", "excessAmount", "baselineSize");

    @Autowired private MutableClock clock;

    @BeforeEach
    void at() {
        clock.set(T0);
    }

    // ------------------------------------------------------------------ data (가짜 fixture만)

    private record Login(long userId, String token) {
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        return new Login(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email), token);
    }

    /** 행 하나. 반환값은 id */
    private long row(long u, String source, String date, String desc, long amount, String txType, String entryKind,
                     String category, String expenseType, String exclusionReason, boolean deleted, String anomalyScore,
                     Long refundOf) {
        LocalDate d = LocalDate.parse(date);
        boolean anomaly = anomalyScore != null;
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, entry_kind, refund_of_id, category, expense_type, classification_reason, billing_day,
                    is_excluded, exclusion_reason, deleted_at, is_anomaly, anomaly_reason, anomaly_score, row_fingerprint)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                u, source, d, desc, desc.toLowerCase(), amount, txType, entryKind, refundOf, category, expenseType,
                "FIXED".equals(expenseType) || "VARIABLE".equals(expenseType) ? "DEFAULT" : null,
                "FIXED".equals(expenseType) ? d.getDayOfMonth() : null, exclusionReason != null, exclusionReason,
                deleted ? Timestamp.from(T0) : null, anomaly, anomaly ? "Z_SCORE" : null,
                anomaly ? new BigDecimal(anomalyScore) : null, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    private long expense(long u, String date, String category, String type, long amount) {
        return row(u, "CSV", date, category + "-" + amount, amount, "EXPENSE", "NORMAL", category, type, null, false, null, null);
    }

    private long anomaly(long u, String date, String category, long amount, String score) {
        return row(u, "CSV", date, "Big " + category, amount, "EXPENSE", "NORMAL", category, "VARIABLE", null, false, score,
                null);
    }

    private void coverage(long u, String from, String to) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', ?, ?, 1345)""", u,
                UUID.randomUUID().toString().replace("-", "").repeat(2), LocalDate.parse(from), LocalDate.parse(to));
    }

    private void event(long u, String type, String status) {
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    retry_count, last_error, claim_token, locked_until)
                VALUES (?, 'TRANSACTION', 1, ?, ?, '{"trigger":"MANUAL_CREATED"}', ?, ?, ?, ?, ?)""",
                UUID.randomUUID(), u, type, status, "DEAD".equals(status) ? 5 : 0,
                "DEAD".equals(status) ? "SERVER_ERROR:500" : null,
                "PROCESSING".equals(status) ? UUID.randomUUID() : null,                 // ck_outbox_claim
                "PROCESSING".equals(status) ? Timestamp.from(T0.plusSeconds(120)) : null);
    }

    /** S1 표준 데이터: 모든 행 종류 */
    private void ledger(long u) {
        coverage(u, "2026-11-01", "2026-11-20");
        expense(u, "2026-11-02", "Shopping", "VARIABLE", 10_000);
        expense(u, "2026-11-03", "Mortgage & Rent", "FIXED", 500_000);
        expense(u, "2026-11-04", "Restaurants", "UNCLASSIFIED", 3_000);
        anomaly(u, "2026-11-05", "Shopping", 90_000, "5.000");                   // 이상 지출도 소비에 포함
        row(u, "CSV", "2026-11-06", "Salary", 3_000_000, "INCOME", "NORMAL", "Paycheck", null, null, false, null, null);
        // 카드대금 이체 양방향: 제외
        row(u, "CSV", "2026-11-07", "Card", 700_000, "EXPENSE", "NORMAL", "Credit Card Payment", null, "CARD_PAYMENT", false,
                null, null);
        row(u, "CSV", "2026-11-07", "Card", 700_000, "INCOME", "NORMAL", "Credit Card Payment", null, "CARD_PAYMENT", false,
                null, null);
        // 환불 매칭: 원거래·취소 행 모두 제외
        long orig = row(u, "CSV", "2026-11-08", "Refunded", 20_000, "EXPENSE", "NORMAL", "Shopping", "VARIABLE",
                "REFUND_MATCHED", false, null, null);
        row(u, "CSV", "2026-11-09", "Refund", 20_000, "EXPENSE", "REFUND", "Shopping", null, "REFUND_MATCHED", false, null,
                orig);
        // 매칭 안 된 취소 행: 제외
        row(u, "CSV", "2026-11-09", "Refund2", 5_000, "EXPENSE", "REFUND", "Shopping", null, "REFUND_UNMATCHED", false, null,
                null);
        // 삭제된 수동 거래: 제외
        row(u, "MANUAL", "2026-11-10", "Deleted", 40_000, "EXPENSE", "NORMAL", "Shopping", "VARIABLE", "MANUAL_DELETED", true,
                null, null);
        expense(u, "2026-11-27", "Shopping", "VARIABLE", 1_000_000);              // 오늘 다음 날: 기간 밖
        expense(u, "2026-10-31", "Shopping", "VARIABLE", 7_000);                  // 지난달
        expense(u, "2026-06-15", "Groceries", "VARIABLE", 1_234);                 // 추이 첫 달
        expense(u, "2026-05-31", "Groceries", "VARIABLE", 2_000);                 // 이번 달 추이 밖, 지난달 추이 첫 달
    }

    private Res call(String path, Login l) {
        return get(path, "Authorization", bearer(l.token()));
    }

    private static JsonNode ok(Res res) {
        assertThat(res.status()).as(res.body()).isEqualTo(200);
        return res.json();
    }

    private static void error(Res res, int status, String code, String field) {
        assertThat(res.status()).as(res.body()).isEqualTo(status);
        assertThat(res.json().get("code").asString()).isEqualTo(code);
        if (field != null) {
            assertThat(res.json().get("errors").get(0).get("field").asString()).isEqualTo(field);
        }
        assertThat(res.body()).doesNotContain("Exception", "at com.", "SELECT");
    }

    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "outbox_recoveries", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT * FROM " + t + " ORDER BY 1")).append('\n');
        }
        return b.toString();
    }

    private static List<String> trend(JsonNode b) {
        List<String> out = new ArrayList<>();
        b.get("monthlyTrend").forEach(m -> out.add(m.get("month").asString() + "=" + m.get("totalSpent").asLong()
                + (m.get("partial").asBoolean() ? "p" : "")));
        return out;
    }

    // ------------------------------------------------------------------ S1

    @Test
    void thisMonthSummaryCountsOnlyIncludedRowsWithHandComputedTotals() {
        Login a = login("p7b-sum-a@example.com");
        ledger(a.userId());
        Login other = login("p7b-sum-b@example.com");
        expense(other.userId(), "2026-11-02", "Shopping", "VARIABLE", 999_999);   // 다른 사용자: 섞이지 않음

        JsonNode b = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(b.propertyNames()).containsExactlyInAnyOrderElementsOf(SUMMARY_FIELDS);
        assertThat(b.get("period").asString()).isEqualTo("THIS_MONTH");
        assertThat(b.get("from").asString()).isEqualTo("2026-11-01");
        assertThat(b.get("to").asString()).isEqualTo("2026-11-26");
        assertThat(b.get("today").asString()).isEqualTo("2026-11-26");
        assertThat(b.get("periodDays").asInt()).isEqualTo(26);
        assertThat(b.get("observedDays").asInt()).isEqualTo(20);   // 수집 11/01~11/20, 삭제된 수동 거래일은 세지 않음
        // 10,000 + 500,000 + 3,000 + 90,000
        assertThat(b.get("totalSpent").asLong()).isEqualTo(603_000);
        assertThat(b.get("fixedSpent").asLong()).isEqualTo(500_000);
        assertThat(b.get("variableSpent").asLong()).isEqualTo(100_000);
        assertThat(b.get("unclassifiedSpent").asLong()).isEqualTo(3_000);
        assertThat(b.get("anomalySpent").asLong()).isEqualTo(90_000);
        assertThat(b.get("anomalyCount").asInt()).isEqualTo(1);
        assertThat(b.get("incomeTotal").asLong()).isEqualTo(3_000_000);
        assertThat(b.get("netAmount").asLong()).isEqualTo(2_397_000);
        assertThat(b.get("analysisPending").asBoolean()).isFalse();
        assertThat(b.get("analysisIntegrity").asString()).isEqualTo("OK");

        JsonNode c = b.get("categories");
        assertThat(c).hasSize(3);
        assertThat(c.get(0).get("category").asString()).isEqualTo("Mortgage & Rent");
        assertThat(c.get(0).get("displayName").asString()).isEqualTo("주거비");
        assertThat(c.get(0).get("amount").asLong()).isEqualTo(500_000);
        assertThat(c.get(0).get("share").asString()).isEqualTo("82.92");   // 500,000 / 603,000 = 82.918…
        assertThat(c.get(0).get("count").asInt()).isEqualTo(1);
        assertThat(c.get(1).get("category").asString()).isEqualTo("Shopping");
        assertThat(c.get(1).get("amount").asLong()).isEqualTo(100_000);
        assertThat(c.get(1).get("share").asString()).isEqualTo("16.58");   // 16.583…
        assertThat(c.get(1).get("count").asInt()).isEqualTo(2);
        assertThat(c.get(2).get("category").asString()).isEqualTo("Restaurants");
        assertThat(c.get(2).get("share").asString()).isEqualTo("0.50");    // 0.4975 → HALF_UP
        assertThat(c.get(0).get("share").isString()).isTrue();

        // 종료 월 포함 6개월, 거래 없는 달은 0, 이번 달만 partial. 기간 합계(603,000)와 범위가 다르다
        assertThat(trend(b)).containsExactly("2026-06=1234", "2026-07=0", "2026-08=0", "2026-09=0", "2026-10=7000",
                "2026-11=603000p");
    }

    @Test
    void lastMonthIsAWholeEndedMonthAndOtherPeriodsWidenTheRange() {
        Login a = login("p7b-sum-last@example.com");
        ledger(a.userId());
        JsonNode last = ok(call(SUMMARY + "?period=LAST_MONTH", a));
        assertThat(last.get("from").asString()).isEqualTo("2026-10-01");
        assertThat(last.get("to").asString()).isEqualTo("2026-10-31");
        assertThat(last.get("totalSpent").asLong()).isEqualTo(7_000);
        assertThat(last.get("incomeTotal").asLong()).isZero();
        assertThat(last.get("netAmount").asLong()).isEqualTo(-7_000);                 // 음수 허용
        assertThat(trend(last)).containsExactly("2026-05=2000", "2026-06=1234", "2026-07=0", "2026-08=0", "2026-09=0",
                "2026-10=7000");                                                      // 끝난 달만: partial 없음

        JsonNode three = ok(call(SUMMARY + "?period=LAST_3_MONTHS", a));
        assertThat(three.get("from").asString()).isEqualTo("2026-09-01");
        assertThat(three.get("totalSpent").asLong()).isEqualTo(610_000);
        JsonNode six = ok(call(SUMMARY + "?period=LAST_6_MONTHS", a));
        assertThat(six.get("from").asString()).isEqualTo("2026-06-01");
        assertThat(six.get("totalSpent").asLong()).isEqualTo(611_234);
        assertThat(six.get("categories").get(3).get("category").asString()).isEqualTo("Groceries");   // 3,000 > 1,234
    }

    @Test
    void emptyLedgerIsAllZerosWithoutProfileAndSixZeroMonths() {
        Login a = login("p7b-sum-empty@example.com");
        JsonNode b = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(b.get("totalSpent").asLong()).isZero();
        assertThat(b.get("incomeTotal").asLong()).isZero();
        assertThat(b.get("netAmount").asLong()).isZero();
        assertThat(b.get("categories")).isEmpty();
        assertThat(b.get("observedDays").asInt()).isZero();
        assertThat(trend(b)).containsExactly("2026-06=0", "2026-07=0", "2026-08=0", "2026-09=0", "2026-10=0", "2026-11=0p");
    }

    @Test
    void lastDayOfMonthMakesTheCurrentMonthNotPartial() {
        clock.set(Instant.parse("2026-11-30T14:59:59Z"));                              // KST 2026-11-30 23:59:59
        Login a = login("p7b-sum-eom@example.com");
        JsonNode b = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(b.get("to").asString()).isEqualTo("2026-11-30");
        assertThat(trend(b).getLast()).isEqualTo("2026-11=0");
        clock.set(Instant.parse("2026-11-30T15:00:00Z"));                              // KST 2026-12-01 00:00
        JsonNode next = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(next.get("from").asString()).isEqualTo("2026-12-01");
        assertThat(trend(next)).containsExactly("2026-07=0", "2026-08=0", "2026-09=0", "2026-10=0", "2026-11=0",
                "2026-12=0p");
    }

    @Test
    void analysisStateIsReportedButDoesNotBlock() {
        Login a = login("p7b-sum-state@example.com");
        ledger(a.userId());
        event(a.userId(), "ClassificationRequested", "PENDING");
        event(a.userId(), "AnomalyCheckRequested", "DEAD");
        JsonNode b = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(b.get("analysisPending").asBoolean()).isTrue();
        assertThat(b.get("analysisIntegrity").asString()).isEqualTo("UNRESOLVED");
        assertThat(b.get("totalSpent").asLong()).isEqualTo(603_000);
    }

    @Test
    void periodIsRequiredAndValidated() {
        Login a = login("p7b-sum-bad@example.com");
        error(call(SUMMARY, a), 400, "INVALID_REQUEST", "period");
        error(call(SUMMARY + "?period=", a), 400, "INVALID_REQUEST", "period");
        error(call(SUMMARY + "?period=LAST_12_MONTHS", a), 400, "INVALID_REQUEST", "period");
        error(call(SUMMARY + "?period=this_month", a), 400, "INVALID_REQUEST", "period");
        error(call(ANOMALIES, a), 400, "INVALID_REQUEST", "period");
    }

    @Test
    void amountsBeyondTheSafeIntegerRangeAre422() {
        Login a = login("p7b-sum-big@example.com");
        // 1조 원 × 9,008건 > 2^53 − 1 (AGENTS §9.3 안전 정수 범위)
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, 'CSV', DATE '2026-11-02', 'big', 'big', 1000000000000, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT',
                       md5(g::text) || md5(g::text) FROM generate_series(1, 9008) g""", a.userId());
        error(call(SUMMARY + "?period=THIS_MONTH", a), 422, "AMOUNT_OUT_OF_RANGE", null);
    }

    // ------------------------------------------------------------------ S4

    /** 같은 카테고리 기준 분포 10건(1,000 … 10,000) + 기준에 들어가면 안 되는 행들. 반환: 대상 이상 지출 id */
    private long baselineLedger(long u) {
        expense(u, "2025-11-20", "Shopping", "VARIABLE", 1_000);                  // 창 시작일 = X − 12개월 (포함)
        String[] dates = {"2026-01-05", "2026-02-05", "2026-03-05", "2026-04-05", "2026-05-05", "2026-06-05",
                "2026-07-05", "2026-08-05", "2026-11-19"};                         // X − 1일 (포함)
        for (int i = 0; i < dates.length; i++) {
            expense(u, dates[i], "Shopping", "VARIABLE", (i + 2) * 1_000L);
        }
        expense(u, "2025-11-19", "Shopping", "VARIABLE", 999_999);               // 창 밖
        expense(u, "2026-03-06", "Shopping", "FIXED", 888_888);                  // 변동비 아님
        expense(u, "2026-03-07", "Shopping", "UNCLASSIFIED", 777_777);           // 미분류
        expense(u, "2026-03-08", "Restaurants", "VARIABLE", 666_666);            // 다른 카테고리
        row(u, "CSV", "2026-03-09", "Refunded", 555_555, "EXPENSE", "NORMAL", "Shopping", "VARIABLE", "REFUND_MATCHED", false,
                null, null);                                                       // 집계 제외(환불된 원거래)
        row(u, "MANUAL", "2026-03-10", "Deleted", 444_444, "EXPENSE", "NORMAL", "Shopping", "VARIABLE", "MANUAL_DELETED", true,
                null, null);                                                       // 삭제
        expense(u, "2026-11-20", "Shopping", "VARIABLE", 333_333);               // 같은 날: 기준 아님
        return anomaly(u, "2026-11-20", "Shopping", 20_000, "4.789");
    }

    @Test
    void anomalyItemsCarryTheIndependentlyComputedBaselineAndExcess() {
        Login a = login("p7b-ano-a@example.com");
        long target = baselineLedger(a.userId());
        long changed = anomaly(a.userId(), "2026-11-21", "Shopping", 30_000, "9.999");      // 저장 점수와 재계산 불일치
        long r1 = anomaly(a.userId(), "2026-11-22", "Restaurants", 50_000, "3.000");       // Restaurants 표본 1건
        long r2 = anomaly(a.userId(), "2026-11-22", "Restaurants", 60_000, "3.000");
        anomaly(a.userId(), "2026-10-30", "Groceries", 70_000, "3.000");                  // THIS_MONTH 밖 (다른 카테고리: Shopping 기준 분포를 바꾸지 않음)
        Login other = login("p7b-ano-b@example.com");
        anomaly(other.userId(), "2026-11-23", "Shopping", 80_000, "3.000");

        String before = dump();
        JsonNode p1 = ok(call(ANOMALIES + "?period=THIS_MONTH&limit=2", a));
        assertThat(p1.propertyNames()).containsExactlyInAnyOrder("period", "from", "to", "items", "nextCursor", "hasNext",
                "analysisPending", "analysisIntegrity");
        assertThat(p1.get("items")).hasSize(2);
        assertThat(p1.get("items").get(0).propertyNames()).containsExactlyInAnyOrderElementsOf(ITEM_FIELDS);
        // 정렬: 거래일 내림차순, 같은 날은 id 내림차순
        assertThat(p1.get("items").get(0).get("transactionId").asLong()).isEqualTo(r2);
        assertThat(p1.get("items").get(1).get("transactionId").asLong()).isEqualTo(r1);
        for (JsonNode it : p1.get("items")) {
            assertThat(it.get("baselineStatus").asString()).isEqualTo("INSUFFICIENT_BASELINE");
            assertThat(it.get("baselineAverage").isNull()).isTrue();                     // 0으로 바꾸지 않는다
            assertThat(it.get("excessAmount").isNull()).isTrue();
            assertThat(it.get("baselineSize").isNull()).isTrue();
        }
        assertThat(p1.get("hasNext").asBoolean()).isTrue();

        JsonNode p2 = ok(call(ANOMALIES + "?period=THIS_MONTH&limit=2&cursor=" + p1.get("nextCursor").asString(), a));
        assertThat(p2.get("items")).hasSize(2);
        JsonNode ch = p2.get("items").get(0);
        assertThat(ch.get("transactionId").asLong()).isEqualTo(changed);
        assertThat(ch.get("baselineStatus").asString()).isEqualTo("BASELINE_CHANGED");
        assertThat(ch.get("excessAmount").isNull()).isTrue();
        JsonNode t = p2.get("items").get(1);
        assertThat(t.get("transactionId").asLong()).isEqualTo(target);
        assertThat(t.get("transactedOn").asString()).isEqualTo("2026-11-20");
        assertThat(t.get("description").asString()).isEqualTo("Big Shopping");
        assertThat(t.get("category").asString()).isEqualTo("Shopping");
        assertThat(t.get("displayName").asString()).isEqualTo("쇼핑");
        assertThat(t.get("amount").asLong()).isEqualTo(20_000);
        assertThat(t.get("baselineStatus").asString()).isEqualTo("AVAILABLE");
        assertThat(t.get("baselineAverage").asString()).isEqualTo("5500.00");            // (1,000 + … + 10,000) / 10
        assertThat(t.get("excessAmount").asLong()).isEqualTo(14_500);                     // 20,000 − 5,500
        assertThat(t.get("baselineSize").asInt()).isEqualTo(10);
        assertThat(p2.get("hasNext").asBoolean()).isFalse();
        assertThat(p2.get("nextCursor").isNull()).isTrue();
        assertThat(p2.toString()).doesNotContain("score", "Score", "zScore");             // 기술 용어 미노출

        // 소비 요약의 이상 지출과 같은 행
        JsonNode s = ok(call(SUMMARY + "?period=THIS_MONTH", a));
        assertThat(s.get("anomalyCount").asInt()).isEqualTo(4);
        assertThat(s.get("anomalySpent").asLong()).isEqualTo(20_000 + 30_000 + 50_000 + 60_000);

        // 다른 사용자: 자기 것만
        JsonNode o = ok(call(ANOMALIES + "?period=THIS_MONTH", other));
        assertThat(o.get("items")).hasSize(1);
        assertThat(o.get("items").get(0).get("amount").asLong()).isEqualTo(80_000);

        assertThat(dump()).isEqualTo(before);                                             // 조회는 아무것도 바꾸지 않는다
    }

    @Test
    void baselineValuesAreWithheldWhileAnalysisIsPendingOrUnresolved() {
        Login a = login("p7b-ano-pending@example.com");
        baselineLedger(a.userId());
        event(a.userId(), "AnomalyCheckRequested", "PROCESSING");
        JsonNode p = ok(call(ANOMALIES + "?period=THIS_MONTH", a));
        assertThat(p.get("analysisPending").asBoolean()).isTrue();
        JsonNode it = p.get("items").get(0);
        assertThat(it.get("baselineStatus").asString()).isEqualTo("ANALYSIS_PENDING");
        assertThat(it.get("baselineAverage").isNull()).isTrue();
        assertThat(it.get("excessAmount").isNull()).isTrue();

        jdbcTemplate.update("DELETE FROM outbox_events WHERE user_id = ?", a.userId());
        event(a.userId(), "ClassificationRequested", "DEAD");
        JsonNode u = ok(call(ANOMALIES + "?period=THIS_MONTH", a));
        assertThat(u.get("analysisIntegrity").asString()).isEqualTo("UNRESOLVED");
        assertThat(u.get("items").get(0).get("baselineStatus").asString()).isEqualTo("ANALYSIS_UNRESOLVED");
        assertThat(u.get("items").get(0).get("excessAmount").isNull()).isTrue();
    }

    @Test
    void baselineChangedAfterDetectionIsNotEstimated() {
        Login a = login("p7b-ano-changed@example.com");
        baselineLedger(a.userId());
        expense(a.userId(), "2026-09-05", "Shopping", "VARIABLE", 4_000);   // 판정 뒤 기준 분포가 바뀜(재판정 전)
        JsonNode it = ok(call(ANOMALIES + "?period=THIS_MONTH", a)).get("items").get(0);
        assertThat(it.get("baselineStatus").asString()).isEqualTo("BASELINE_CHANGED");
        assertThat(it.get("baselineAverage").isNull()).isTrue();
        assertThat(it.get("baselineSize").isNull()).isTrue();
    }

    @Test
    void cursorLimitAndEmptyResultsFollowTheListContract() {
        Login a = login("p7b-ano-cursor@example.com");
        JsonNode empty = ok(call(ANOMALIES + "?period=LAST_6_MONTHS", a));
        assertThat(empty.get("items")).isEmpty();
        assertThat(empty.get("hasNext").asBoolean()).isFalse();
        error(call(ANOMALIES + "?period=THIS_MONTH&limit=0", a), 400, "INVALID_REQUEST", null);
        error(call(ANOMALIES + "?period=THIS_MONTH&limit=101", a), 400, "INVALID_REQUEST", null);
        error(call(ANOMALIES + "?period=THIS_MONTH&cursor=not-a-cursor", a), 400, "INVALID_REQUEST", "cursor");
        error(call(ANOMALIES + "?period=THIS_MONTH&cursor=eyJrIjpbIngiLDFdfQ", a), 400, "INVALID_REQUEST", "cursor");
        assertThat(ok(call(ANOMALIES + "?period=THIS_MONTH&limit=100", a)).get("items")).isEmpty();
    }

    // ------------------------------------------------------------------ 보안

    @Test
    void authenticationAndEmailVerificationAreRequired() {
        for (String path : List.of(SUMMARY + "?period=THIS_MONTH", ANOMALIES + "?period=THIS_MONTH")) {
            error(get(path), 401, "UNAUTHORIZED", null);
        }
        String unverified = signupAndLogin("p7b-unverified@example.com", "Passw0rd!demo");
        for (String path : List.of(SUMMARY + "?period=THIS_MONTH", ANOMALIES + "?period=THIS_MONTH")) {
            error(get(path, "Authorization", bearer(unverified)), 403, "EMAIL_NOT_VERIFIED", null);
        }
    }
}
