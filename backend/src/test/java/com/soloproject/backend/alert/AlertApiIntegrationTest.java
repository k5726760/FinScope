package com.soloproject.backend.alert;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.soloproject.backend.analysis.anomaly.AnomalyAlertWriter;
import com.soloproject.backend.analysis.forecast.BudgetAlertWriter;
import com.soloproject.backend.importbatch.ImportLedgerWriter;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * P6-5 알림 목록·읽음 API (API §1.6·§6): 실제 HTTP·JWT·Security 필터 + 테스트 전용 DB {@code soloproject_test}.
 * 알림은 P5 writer({@link AnomalyAlertWriter}·{@link BudgetAlertWriter})를 직접 호출해 만들고, 저장 데이터 오류만 SQL로 넣는다.
 * 거래 fixture는 SQL로 넣는다(아웃박스·분석 없음). Analytics·relay는 쓰지 않는다.
 */
@ExtendWith(OutputCaptureExtension.class)
class AlertApiIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/alerts";
    private static final Instant BASE = Instant.parse("2026-11-24T06:31:05.000000Z");

    @Autowired
    AnomalyAlertWriter anomalyWriter;

    @Autowired
    BudgetAlertWriter budgetWriter;

    @Autowired
    ImportLedgerWriter ledgerWriter;

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private record Login(String token, long userId) {
    }

    /** 본문 없는 PATCH 응답 (HttpApiTest.Res 생성자는 다른 패키지에서 쓸 수 없다) */
    private record Raw(int status, String body) {
        JsonNode json() {
            return JSON.readTree(body);
        }
    }

    private Login login(String email) {
        String token = signupVerifiedAndLogin(email, "Password123!");
        return new Login(token, jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email));
    }

    private Res list(Login l, String query, String... headers) {
        List<String> h = new ArrayList<>(List.of("Authorization", bearer(l.token())));
        h.addAll(List.of(headers));
        return get(PATH + (query.isEmpty() ? "" : "?" + query), h.toArray(String[]::new));
    }

    /** 본문 없는 PATCH (HttpApiTest.patchJson은 JSON 본문을 보낸다) */
    private Raw patchRead(String token, String alertId, String... headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH + "/" + alertId + "/read"))
                .method("PATCH", HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(10));
        if (token != null) {
            b.header("Authorization", bearer(token));
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Raw(r.statusCode(), r.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private long csvTx(long userId, String description, long amount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'CSV', DATE '2019-09-22', ?, ?, ?, 'EXPENSE', 'Restaurants', 'VARIABLE', 'DEFAULT', ?)
                RETURNING id""", Long.class, userId, description, description.toLowerCase(), amount, fingerprint());
    }

    private long deletedManualTx(long userId, String description, long amount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint, is_excluded,
                    exclusion_reason, deleted_at)
                VALUES (?, 'MANUAL', DATE '2019-09-23', ?, ?, ?, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT', ?, TRUE,
                    'MANUAL_DELETED', now())
                RETURNING id""", Long.class, userId, description, description.toLowerCase(), amount, fingerprint());
    }

    private static String fingerprint() {
        return UUID.randomUUID().toString().replace("-", "").repeat(2);
    }

    private long anomaly(long userId, long txId, long amount, String score, Instant at) {
        anomalyWriter.insert(new AnomalyAlertWriter.Alert(userId, txId, LocalDate.parse("2019-09-22"), "Restaurants",
                amount, score == null ? null : new java.math.BigDecimal(score)), at);
        return jdbcTemplate.queryForObject("SELECT id FROM alerts WHERE transaction_id = ?", Long.class, txId);
    }

    private long budget(long userId, LocalDate date, long spent, long budget, Instant at) {
        budgetWriter.insert(userId, date, spent, budget, at);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM alerts WHERE user_id = ? AND alert_date = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED'",
                Long.class, userId, java.sql.Date.valueOf(date));
    }

    /** 저장 데이터 오류 fixture용 직접 INSERT */
    private long rawAlert(long userId, Long txId, String type, String payloadJson, Instant at) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO alerts (user_id, transaction_id, alert_type, alert_date, message, payload, created_at)
                VALUES (?, ?, ?, DATE '2019-09-30', 'm', ?::jsonb, ?) RETURNING id""", Long.class, userId, txId, type,
                payloadJson, java.sql.Timestamp.from(at));
    }

    /** 사용자 데이터 테이블 전체 내용 (flyway 기록 제외) */
    private Map<String, String> dbState() {
        Map<String, String> state = new LinkedHashMap<>();
        for (String t : jdbcTemplate.queryForList("SELECT quote_ident(tablename) FROM pg_tables WHERE schemaname = 'public' "
                + "AND tablename <> 'flyway_schema_history' ORDER BY tablename", String.class)) {
            state.put(t, jdbcTemplate.queryForObject("SELECT coalesce(string_agg(to_jsonb(x)::text, '|' ORDER BY "
                    + "to_jsonb(x)::text), '') FROM " + t + " x", String.class));
        }
        return state;
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(i -> ids.add(i.get("id").asLong()));
        return ids;
    }

    private List<Long> dbOrder(long userId, boolean unreadOnly) {
        return jdbcTemplate.queryForList("SELECT id FROM alerts WHERE user_id = ?" + (unreadOnly ? " AND NOT is_read" : "")
                + " ORDER BY created_at DESC, id DESC", Long.class, userId);
    }

    /** 커서를 따라 모든 페이지를 읽는다 */
    private List<Long> walk(Login l, int limit, String filter) {
        List<Long> all = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 500; guard++) {
            String q = "limit=" + limit + filter + (cursor == null ? "" : "&cursor=" + cursor);
            Res r = list(l, q);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            JsonNode b = r.json();
            assertThat(b.get("items").size()).isLessThanOrEqualTo(limit);
            all.addAll(ids(b));
            if (!b.get("hasNext").asBoolean()) {
                assertThat(b.get("nextCursor").isNull()).isTrue();
                return all;
            }
            assertThat(b.get("items").size()).isEqualTo(limit);
            cursor = b.get("nextCursor").asString();
        }
        throw new AssertionError("too many pages");
    }

    private static void assertError(Res r, int status, String code, String traceId) {
        assertError(new Raw(r.status(), r.body()), status, code, traceId);
    }

    private static void assertError(Raw r, int status, String code, String traceId) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        JsonNode e = r.json();
        assertThat(e.get("code").asString()).isEqualTo(code);
        if (traceId != null) {
            assertThat(e.get("traceId").asString()).isEqualTo(traceId);
        }
    }

    // ------------------------------------------------------------------ 목록 형식·payload·transactionDeleted

    @Test
    void listShowsWriterAlertsWithPublicPayloadAndTransactionDeleted() {
        Login a = login("alert-a@example.com");
        long live = csvTx(a.userId(), "SECRET-DESC-LIVE 원문", 176_330);
        long gone = deletedManualTx(a.userId(), "SECRET-DESC-GONE 원문", 50_000);
        long a1 = anomaly(a.userId(), live, 176_330, "5.746", BASE.plusSeconds(3));
        long a2 = anomaly(a.userId(), gone, 50_000, null, BASE.plusSeconds(2));
        long b1 = budget(a.userId(), LocalDate.parse("2019-09-30"), 152_000, 120_000, BASE.plusSeconds(1));

        Res r = list(a, "");
        assertThat(r.status()).isEqualTo(200);
        JsonNode body = r.json();
        assertThat(body.propertyNames()).containsExactly("items", "nextCursor", "hasNext");
        assertThat(ids(body)).containsExactly(a1, a2, b1);
        assertThat(body.get("hasNext").asBoolean()).isFalse();
        assertThat(body.get("nextCursor").isNull()).isTrue();

        JsonNode first = body.get("items").get(0);
        assertThat(first.propertyNames()).containsExactly("id", "alertType", "alertDate", "message", "transactionId",
                "payload", "transactionDeleted", "transactionState", "isRead", "createdAt");
        assertThat(first.get("alertType").asString()).isEqualTo("ANOMALY_DETECTED");
        assertThat(first.get("alertDate").asString()).isEqualTo("2019-09-22");
        assertThat(first.get("message").asString()).isEqualTo("이상 지출이 감지되었습니다: Restaurants 176,330원");
        assertThat(first.get("transactionId").asLong()).isEqualTo(live);
        assertThat(first.get("payload").toString())
                .isEqualTo("{\"amount\":176330,\"anomalyScore\":\"5.746\",\"category\":\"Restaurants\"}");   // WU-D
        assertThat(first.get("payload").get("amount").isIntegralNumber()).isTrue();
        assertThat(first.get("transactionDeleted").asBoolean()).isFalse();
        assertThat(first.get("transactionState").asString()).isEqualTo("ACTIVE");
        assertThat(first.get("isRead").asBoolean()).isFalse();
        assertThat(first.get("createdAt").asString()).isEqualTo("2026-11-24T15:31:08+09:00");

        JsonNode second = body.get("items").get(1);
        assertThat(second.get("payload").toString())
                .isEqualTo("{\"amount\":50000,\"anomalyScore\":null,\"category\":\"Restaurants\"}");
        assertThat(second.get("transactionDeleted").isBoolean()).isTrue();
        assertThat(second.get("transactionDeleted").asBoolean()).isTrue();
        assertThat(second.get("transactionState").asString()).isEqualTo("DELETED");

        JsonNode third = body.get("items").get(2);
        assertThat(third.get("alertType").asString()).isEqualTo("DAILY_BUDGET_EXCEEDED");
        assertThat(third.get("message").asString()).isEqualTo("일일 예산을 초과했습니다: 2019-09-30 지출 152,000원, 예산 120,000원");
        // X12: 예산 근거 budgetBasis 추가는 승인된 의도적 계약 변경 (기존 다섯 유형은 CONFIRMED, SPEC §3.F)
        assertThat(third.get("payload").toString())
                .isEqualTo("{\"spent\":152000,\"budget\":120000,\"over\":32000,\"budgetBasis\":\"CONFIRMED\"}");
        assertThat(jdbcTemplate.queryForObject("SELECT payload->>'budget_basis' FROM alerts WHERE id = ?", String.class, b1))
                .isEqualTo("CONFIRMED");
        assertThat(third.get("transactionId").isNull()).isTrue();
        assertThat(third.get("transactionDeleted").isNull()).isTrue();
        assertThat(third.get("transactionState").isNull()).isTrue();

        assertThat(r.body()).doesNotContain("SECRET-DESC", "원문", "amount_krw", "anomaly_score", "transacted_on",
                "transaction_id");
    }

    @Test
    void emptyListAndZeroAmountPayload() {
        Login a = login("alert-empty@example.com");
        assertThat(list(a, "").body()).isEqualTo("{\"items\":[],\"nextCursor\":null,\"hasNext\":false}");
        assertThat(list(a, "unreadOnly=true").body()).isEqualTo("{\"items\":[],\"nextCursor\":null,\"hasNext\":false}");

        long tx = csvTx(a.userId(), "zero", 1);
        rawAlert(a.userId(), tx, "ANOMALY_DETECTED", "{\"amount_krw\":0,\"anomaly_score\":\"0.000\"}", BASE);
        JsonNode item = list(a, "").json().get("items").get(0);
        assertThat(item.get("payload").toString()).isEqualTo("{\"amount\":0,\"anomalyScore\":\"0.000\",\"category\":null}");
    }

    // ------------------------------------------------------------------ 2026-12-03 P6-7d 개선 WU-D

    /**
     * 이상 지출 알림이 생긴 뒤 원거래가 환불 매칭되면 같은 알림이 REFUNDED로 보이고 생성 당시 기록은 그대로다.
     * 매칭은 운영 {@link ImportLedgerWriter#link}(CSV 적재와 같은 UPDATE)로 만든다. 삭제 + 환불 동시 조합은 DB CHECK
     * {@code ck_tx_deleted_manual_only}(삭제는 수동 거래만)·{@code ck_tx_deleted_reason}으로 저장할 수 없어 여기서 만들지 않고,
     * 방어적 우선순위(DELETED &gt; REFUNDED &gt; ACTIVE)는 DB 없는 {@code AlertViewMapperTest}가 확인한다.
     * (2026-12-03 첫 실행에서 CSV 거래에 deleted_at을 넣어 CHECK에 걸린 픽스처 오류를 고쳤다.)
     */
    @Test
    void refundMatchedOriginalShowsRefundedWhileThePastAlertRecordIsUnchanged() {
        Login a = login("alert-state@example.com");
        long original = csvTx(a.userId(), "refunded", 70_000);
        long alertId = anomaly(a.userId(), original, 70_000, "4.0", BASE);
        assertThat(patchRead(a.token(), String.valueOf(alertId)).status()).isEqualTo(204);
        String storedBefore = alertRowText(alertId);
        JsonNode before = list(a, "").json().get("items").get(0);
        assertThat(before.get("transactionState").asString()).isEqualTo("ACTIVE");

        long refund = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, entry_kind, category, row_fingerprint, is_excluded, exclusion_reason)
                VALUES (?, 'CSV', DATE '2019-09-25', 'refunded', 'refunded', 70000, 'EXPENSE', 'REFUND', 'Restaurants', ?,
                    TRUE, 'REFUND_UNMATCHED')
                RETURNING id""", Long.class, a.userId(), fingerprint());
        ledgerWriter.link(refund, original, BASE.plusSeconds(60));
        assertThat(jdbcTemplate.queryForObject("SELECT exclusion_reason FROM transactions WHERE id = ?", String.class,
                original)).isEqualTo("REFUND_MATCHED");

        Res r = list(a, "");
        assertThat(r.status()).isEqualTo(200);
        JsonNode items = r.json().get("items");
        assertThat(items).hasSize(1);
        JsonNode after = items.get(0);
        assertThat(after.get("id").asLong()).isEqualTo(alertId);
        assertThat(after.get("transactionId").asLong()).isEqualTo(original);
        assertThat(after.get("transactionState").asString()).isEqualTo("REFUNDED");
        assertThat(after.get("transactionDeleted").isBoolean()).isTrue();
        assertThat(after.get("transactionDeleted").asBoolean()).isFalse();
        assertThat(after.get("message").asString()).isEqualTo("이상 지출이 감지되었습니다: Restaurants 70,000원");
        assertThat(after.get("payload").toString())
                .isEqualTo("{\"amount\":70000,\"anomalyScore\":\"4.0\",\"category\":\"Restaurants\"}");
        assertThat(after.get("alertDate").asString()).isEqualTo(before.get("alertDate").asString());
        assertThat(after.get("createdAt").asString()).isEqualTo(before.get("createdAt").asString());
        assertThat(after.get("isRead").asBoolean()).isTrue();
        assertThat(alertRowText(alertId)).isEqualTo(storedBefore);   // 저장 message·payload·is_read·created_at 불변
        assertThat(r.body()).doesNotContain("isAnomaly", "is_anomaly", "exclusion", "REFUND_MATCHED");
    }

    private String alertRowText(long alertId) {
        return jdbcTemplate.queryForObject("SELECT to_jsonb(a)::text FROM alerts a WHERE id = ?", String.class, alertId);
    }

    @Test
    void categoryIsTheStoredValueAndPastAlertsWithoutItAreNullWithoutChangingData() {
        Login a = login("alert-category@example.com");
        long tx = csvTx(a.userId(), "cat", 128_000);
        long withCategory = anomaly(a.userId(), tx, 128_000, "3.0", BASE.plusSeconds(2));
        long tx2 = csvTx(a.userId(), "old", 1_000);
        long old = rawAlert(a.userId(), tx2, "ANOMALY_DETECTED", "{\"amount_krw\":1000,\"anomaly_score\":null}",
                BASE.plusSeconds(1));
        jdbcTemplate.update("UPDATE transactions SET category = 'Shopping' WHERE id = ?", tx);   // 현재 거래 카테고리 변경
        Map<String, String> before = dbState();

        JsonNode items = list(a, "").json().get("items");
        assertThat(ids(list(a, "").json())).containsExactly(withCategory, old);
        assertThat(items.get(0).get("payload").get("category").asString()).isEqualTo("Restaurants");   // 덮지 않음
        assertThat(items.get(0).get("message").asString()).isEqualTo("이상 지출이 감지되었습니다: Restaurants 128,000원");
        assertThat(items.get(1).get("payload").has("category")).isTrue();
        assertThat(items.get(1).get("payload").get("category").isNull()).isTrue();
        assertThat(dbState()).isEqualTo(before);   // 알림 message·payload·is_read 그대로, 일괄 수정·재생성 없음
    }

    @Test
    void readMarkingAndUnreadOnlyKeepWorkingWithTheNewFields() {
        Login a = login("alert-read-wud@example.com");
        long tx = csvTx(a.userId(), "r", 9_000);
        long id = anomaly(a.userId(), tx, 9_000, "2.9", BASE);
        assertThat(patchRead(a.token(), String.valueOf(id)).status()).isEqualTo(204);
        assertThat(list(a, "unreadOnly=true").body()).isEqualTo("{\"items\":[],\"nextCursor\":null,\"hasNext\":false}");
        JsonNode item = list(a, "").json().get("items").get(0);
        assertThat(item.get("isRead").asBoolean()).isTrue();
        assertThat(item.get("transactionState").asString()).isEqualTo("ACTIVE");
    }

    // ------------------------------------------------------------------ limit·unreadOnly 검증

    @Test
    void limitDefaultsTo50AndAcceptsOneAndHundred() {
        Login a = login("alert-limit@example.com");
        for (int i = 0; i < 101; i++) {
            budget(a.userId(), LocalDate.parse("2019-01-01").plusDays(i), 2, 1, BASE.plusSeconds(i));
        }
        JsonNode def = list(a, "").json();
        assertThat(def.get("items").size()).isEqualTo(50);
        assertThat(def.get("hasNext").asBoolean()).isTrue();
        JsonNode hundred = list(a, "limit=100").json();
        assertThat(hundred.get("items").size()).isEqualTo(100);
        assertThat(hundred.get("hasNext").asBoolean()).isTrue();
        JsonNode rest = list(a, "limit=100&cursor=" + hundred.get("nextCursor").asString()).json();
        assertThat(rest.get("items").size()).isEqualTo(1);
        assertThat(rest.get("hasNext").asBoolean()).isFalse();
        assertThat(rest.get("nextCursor").isNull()).isTrue();
        JsonNode one = list(a, "limit=1").json();
        assertThat(ids(one)).containsExactly(dbOrder(a.userId(), false).get(0));
        assertThat(one.get("hasNext").asBoolean()).isTrue();
    }

    @Test
    void invalidLimitUnreadOnlyAndCursorAre400WithTraceId() {
        Login a = login("alert-bad@example.com");
        for (String q : new String[] {"limit=0", "limit=101", "limit=-1", "limit=abc", "limit=1.5"}) {
            Res r = list(a, q, "X-Request-Id", "trace-alert-limit");
            assertError(r, 400, "INVALID_REQUEST", "trace-alert-limit");
            assertThat(r.json().get("errors").findValuesAsString("field")).as(q).containsExactly("limit");
        }
        for (String v : new String[] {"yes", "on", "1", "0", "TRUE", "False", "", "%20true"}) {
            Res r = list(a, "unreadOnly=" + v, "X-Request-Id", "trace-alert-unread");
            assertError(r, 400, "INVALID_REQUEST", "trace-alert-unread");
            assertThat(r.json().get("errors").findValuesAsString("field")).as(v).containsExactly("unreadOnly");
        }
        java.util.function.Function<String, String> b64 = s -> java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(s.getBytes(StandardCharsets.UTF_8));
        for (String c : new String[] {"!!!", b64.apply("nope"), b64.apply("{\"k\":[\"2026-11-24T06:31:05Z\"]}"),
                b64.apply("{\"k\":[\"bad-date\",1]}"), b64.apply("{\"k\":[\"2026-11-24T06:31:05Z\",\"1\"]}"),
                b64.apply("{\"k\":[\"2026-11-24T06:31:05Z\",0]}")}) {
            Res r = list(a, "cursor=" + c, "X-Request-Id", "trace-alert-cursor");
            assertError(r, 400, "INVALID_REQUEST", "trace-alert-cursor");
            assertThat(r.json().get("errors").findValuesAsString("field")).as(c).containsExactly("cursor");
        }
    }

    @Test
    void unreadOnlyFiltersAndBothListsSortByCreatedAtThenId() {
        Login a = login("alert-unread@example.com");
        List<Long> made = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            made.add(budget(a.userId(), LocalDate.parse("2019-02-01").plusDays(i), 2, 1, BASE.plusSeconds(i % 3)));
        }
        jdbcTemplate.update("UPDATE alerts SET is_read = TRUE WHERE id IN (?, ?)", made.get(1), made.get(4));
        assertThat(ids(list(a, "").json())).containsExactlyElementsOf(dbOrder(a.userId(), false)).hasSize(6);
        assertThat(ids(list(a, "unreadOnly=false").json())).containsExactlyElementsOf(dbOrder(a.userId(), false));
        JsonNode unread = list(a, "unreadOnly=true").json();
        assertThat(ids(unread)).containsExactlyElementsOf(dbOrder(a.userId(), true)).hasSize(4)
                .doesNotContain(made.get(1), made.get(4));
        unread.get("items").forEach(i -> assertThat(i.get("isRead").asBoolean()).isFalse());
        // 같은 초(created_at 동일)인 두 행은 id 내림차순
        assertThat(ids(list(a, "").json()).subList(0, 2)).containsExactly(made.get(5), made.get(2));
    }

    // ------------------------------------------------------------------ 커서 경계

    @Test
    void cursorWalkHasNoGapsOrDuplicatesAcrossMicrosecondsAndSameMicrosecondIds() {
        Login a = login("alert-cursor@example.com");
        Instant[] times = {
            BASE.plusNanos(123_456_000), BASE.plusNanos(123_456_000), BASE.plusNanos(123_456_000),   // 같은 마이크로초 3건
            BASE.plusNanos(123_457_000), BASE.plusNanos(123_455_000),                                 // 같은 초, 1µs 차이
            BASE.plusNanos(999_999_000), BASE, BASE.plusSeconds(1), BASE.minusNanos(1_000)};
        for (int i = 0; i < times.length; i++) {
            budget(a.userId(), LocalDate.parse("2019-03-01").plusDays(i), 2, 1, times[i]);
        }
        List<java.sql.Timestamp> stored = jdbcTemplate.queryForList(
                "SELECT created_at FROM alerts WHERE user_id = ? ORDER BY id", java.sql.Timestamp.class, a.userId());
        assertThat(stored.get(0).toInstant()).isEqualTo(times[0]);   // DB가 마이크로초를 보존
        List<Long> expected = dbOrder(a.userId(), false);
        assertThat(expected).hasSize(times.length);
        for (int limit : new int[] {1, 2, 3, 4, 100}) {
            assertThat(walk(a, limit, "")).as("limit=" + limit).containsExactlyElementsOf(expected);
        }
        // 같은 마이크로초 3건은 id 내림차순으로 이어진다
        List<Long> sameMicro = jdbcTemplate.queryForList("SELECT id FROM alerts WHERE user_id = ? AND created_at = ? "
                + "ORDER BY id DESC", Long.class, a.userId(), java.sql.Timestamp.from(times[0]));
        assertThat(sameMicro).hasSize(3);
        int at = expected.indexOf(sameMicro.get(0));
        assertThat(expected.subList(at, at + 3)).containsExactlyElementsOf(sameMicro);

        // 커서가 같은 마이크로초 3건 중 가운데에서 끊겨도 나머지만 이어서 나온다
        JsonNode p = list(a, "limit=" + (at + 2)).json();
        assertThat(ids(p).getLast()).isEqualTo(sameMicro.get(1));
        assertThat(ids(list(a, "limit=100&cursor=" + p.get("nextCursor").asString()).json()))
                .containsExactlyElementsOf(expected.subList(at + 2, expected.size()));

        // unreadOnly 걷기도 같은 규칙
        jdbcTemplate.update("UPDATE alerts SET is_read = TRUE WHERE id IN (?, ?)", sameMicro.get(1), expected.get(0));
        List<Long> unread = dbOrder(a.userId(), true);
        for (int limit : new int[] {1, 2, 3}) {
            assertThat(walk(a, limit, "&unreadOnly=true")).containsExactlyElementsOf(unread);
        }
    }

    @Test
    void filterChangeStartsFromTheFirstPageAndCursorCarriesNoFilter() {
        Login a = login("alert-filter@example.com");
        List<Long> made = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            made.add(budget(a.userId(), LocalDate.parse("2019-04-01").plusDays(i), 2, 1, BASE.plusSeconds(i)));
        }
        jdbcTemplate.update("UPDATE alerts SET is_read = TRUE WHERE id = ?", made.get(2));
        JsonNode all1 = list(a, "limit=1").json();
        // 계약: unreadOnly를 바꾸면 커서 없이 첫 페이지부터. 새 필터 첫 페이지는 필터 기준 처음부터 나온다
        assertThat(ids(list(a, "unreadOnly=true&limit=2").json())).containsExactly(made.get(3), made.get(1));
        // 커서에는 필터가 없으므로 서버는 구분하지 못한다: 다른 필터의 커서는 그 정렬 키 이후의 필터 결과를 준다
        assertThat(ids(list(a, "unreadOnly=true&cursor=" + all1.get("nextCursor").asString()).json()))
                .containsExactly(made.get(1), made.get(0));
    }

    // ------------------------------------------------------------------ 인증·격리

    @Test
    void authenticationIsRequired() {
        assertError(get(PATH), 401, "UNAUTHORIZED", null);
        assertError(get(PATH, "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED", null);
        assertError(patchRead(null, "1"), 401, "UNAUTHORIZED", null);
        assertError(patchRead("not-a-jwt", "1"), 401, "UNAUTHORIZED", null);
    }

    @Test
    void usersSeeAndChangeOnlyTheirOwnAlerts() {
        Login a = login("alert-owner@example.com");
        Login b = login("alert-other@example.com");
        long aTx = deletedManualTx(a.userId(), "A-ONLY-DESC", 9_999);
        long aAlert = anomaly(a.userId(), aTx, 9_999, "3.100", BASE.plusSeconds(5));
        long bAlert = budget(b.userId(), LocalDate.parse("2019-05-01"), 300, 200, BASE);

        assertThat(ids(list(b, "").json())).containsExactly(bAlert);
        assertThat(list(b, "").body()).doesNotContain("A-ONLY-DESC", "9999", "3.100");
        // A의 정렬 키로 만든 커서를 B가 보내도 B의 행만 나온다
        String aCursor = AlertCursor.encode(JSON, BASE.plusSeconds(10), aAlert + 1000);
        assertThat(ids(list(b, "cursor=" + aCursor).json())).containsExactly(bAlert);

        Map<String, String> before = dbState();
        Raw other = patchRead(b.token(), String.valueOf(aAlert), "X-Request-Id", "trace-alert-404");
        assertError(other, 404, "RESOURCE_NOT_FOUND", "trace-alert-404");
        Raw missing = patchRead(b.token(), "999999999", "X-Request-Id", "trace-alert-404b");
        assertError(missing, 404, "RESOURCE_NOT_FOUND", "trace-alert-404b");
        // 다른 사용자 알림과 없는 알림의 응답이 같은 모양이다(존재 여부를 구분하지 않음)
        assertThat(other.json().get("message").asString()).isEqualTo(missing.json().get("message").asString());
        assertThat(other.json().has("errors")).isFalse();
        assertThat(dbState()).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT is_read FROM alerts WHERE id = ?", Boolean.class, aAlert)).isFalse();

        assertError(patchRead(a.token(), "abc"), 400, "INVALID_REQUEST", null);
        assertError(patchRead(a.token(), "0"), 404, "RESOURCE_NOT_FOUND", null);
        assertError(patchRead(a.token(), "-5"), 404, "RESOURCE_NOT_FOUND", null);
    }

    @Test
    void anomalyAlertLinkedToAnotherUsersTransactionIsADataErrorNotLeaked(CapturedOutput output) {
        Login a = login("alert-leak-a@example.com");
        Login b = login("alert-leak-b@example.com");
        long aTx = deletedManualTx(a.userId(), "LEAK-DESC", 4_321);
        long bad = rawAlert(b.userId(), aTx, "ANOMALY_DETECTED", "{\"amount_krw\":4321,\"anomaly_score\":\"9.999\"}",
                BASE);
        Res r = list(b, "", "X-Request-Id", "trace-alert-leak");
        assertError(r, 500, "INTERNAL_ERROR", "trace-alert-leak");
        assertThat(r.body()).doesNotContain("LEAK-DESC", "4321", "9.999", "transactionDeleted", "transactionState",
                "DELETED");
        assertThat(output.getAll()).contains("alertId=" + bad, "key=transaction_id");
    }

    // ------------------------------------------------------------------ 저장 데이터 오류

    @Test
    void corruptStoredPayloadIs500WithoutValuesInResponseOrLog(CapturedOutput output) {
        Login a = login("alert-corrupt@example.com");
        long tx = csvTx(a.userId(), "CORRUPT-DESC", 1);
        String[][] cases = {
            {"ANOMALY_DETECTED", "{\"anomaly_score\":\"7.77\",\"category\":\"SECRETCAT\"}", "amount_krw"},
            {"ANOMALY_DETECTED", "{\"amount_krw\":\"8888888\",\"anomaly_score\":null}", "amount_krw"},
            {"ANOMALY_DETECTED", "{\"amount_krw\":8888888}", "anomaly_score"},
            {"ANOMALY_DETECTED", "{\"amount_krw\":8888888,\"anomaly_score\":7.77}", "anomaly_score"},
            {"DAILY_BUDGET_EXCEEDED", "{\"spent\":8888888,\"budget\":7777777}", "over"},
            {"DAILY_BUDGET_EXCEEDED", "{\"spent\":8888888,\"budget\":\"7777777\",\"over\":1}", "budget"},
            {"DAILY_BUDGET_EXCEEDED", null, "payload"},
            {"ANOMALY_DETECTED_NOTX", "{\"amount_krw\":8888888,\"anomaly_score\":null}", "transaction_id"}};
        for (String[] c : cases) {
            jdbcTemplate.update("DELETE FROM alerts WHERE user_id = ?", a.userId());
            boolean noTx = c[0].endsWith("_NOTX");
            String type = noTx ? "ANOMALY_DETECTED" : c[0];
            Long link = "ANOMALY_DETECTED".equals(type) && !noTx ? tx : null;
            long id = rawAlert(a.userId(), link, type, c[1], BASE);
            Res r = list(a, "", "X-Request-Id", "trace-alert-500");
            assertError(r, 500, "INTERNAL_ERROR", "trace-alert-500");
            assertThat(r.json().get("message").asString()).isEqualTo("서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
            assertThat(r.json().has("errors")).isFalse();
            assertThat(r.body()).as(c[2]).doesNotContain("8888888", "7777777", "7.77", "SECRETCAT", "CORRUPT-DESC",
                    "Exception", "at com.");
            assertThat(output.getAll()).as(c[2]).contains("Stored alert data error alertId=" + id + " alertType="
                    + type + " key=" + c[2]);
        }
        assertThat(output.getAll()).doesNotContain("8888888", "7777777", "SECRETCAT", "CORRUPT-DESC");
        // 손상된 행을 건너뛰고 정상 행만 돌려주지 않는다
        jdbcTemplate.update("DELETE FROM alerts WHERE user_id = ?", a.userId());
        budget(a.userId(), LocalDate.parse("2019-06-01"), 2, 1, BASE.plusSeconds(1));
        rawAlert(a.userId(), null, "DAILY_BUDGET_EXCEEDED", "{\"spent\":2}", BASE);
        assertThat(list(a, "").status()).isEqualTo(500);
        assertThat(list(a, "limit=1").status()).isEqualTo(200);   // 손상 행이 페이지 밖(limit + 1 확인용)이면 영향 없음
    }

    // ------------------------------------------------------------------ 읽음

    @Test
    void markReadIs204IdempotentAndChangesOnlyThatAlert() {
        Login a = login("alert-read@example.com");
        Login b = login("alert-read-b@example.com");
        long tx = csvTx(a.userId(), "read", 10);
        long target = anomaly(a.userId(), tx, 10, "2.600", BASE.plusSeconds(2));
        long other = budget(a.userId(), LocalDate.parse("2019-07-01"), 2, 1, BASE.plusSeconds(1));
        long bAlert = budget(b.userId(), LocalDate.parse("2019-07-01"), 2, 1, BASE);

        Map<String, String> before = dbState();
        Raw first = patchRead(a.token(), String.valueOf(target));
        assertThat(first.status()).isEqualTo(204);
        assertThat(first.body()).isEmpty();
        Map<String, String> after = dbState();
        for (String t : before.keySet()) {
            if (!t.equals("alerts")) {
                assertThat(after.get(t)).as(t).isEqualTo(before.get(t));
            }
        }
        String alertsBefore = before.get("alerts").replaceFirst(
                "(\"id\": " + target + ", [^|]*\"is_read\": )false", "$1true");
        assertThat(after.get("alerts")).isEqualTo(alertsBefore);   // 대상 행의 is_read만 바뀜(created_at 등 그대로)

        Raw again = patchRead(a.token(), String.valueOf(target));
        assertThat(again.status()).isEqualTo(204);
        assertThat(again.body()).isEmpty();
        assertThat(dbState()).isEqualTo(after);

        assertThat(ids(list(a, "unreadOnly=true").json())).containsExactly(other);
        JsonNode all = list(a, "").json();
        assertThat(ids(all)).containsExactly(target, other);
        assertThat(all.get("items").get(0).get("isRead").asBoolean()).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT is_read FROM alerts WHERE id = ?", Boolean.class, bAlert)).isFalse();
    }

    @Test
    void concurrentReadsOfTheSameAlertAllSucceed() {
        Login a = login("alert-concurrent@example.com");
        long target = budget(a.userId(), LocalDate.parse("2019-08-01"), 2, 1, BASE.plusSeconds(1));
        long other = budget(a.userId(), LocalDate.parse("2019-08-02"), 2, 1, BASE);
        Map<String, String> before = dbState();
        List<Integer> statuses = concurrently(8, i -> patchRead(a.token(), String.valueOf(target)).status());
        assertThat(statuses).containsOnly(204).hasSize(8);
        assertThat(jdbcTemplate.queryForObject("SELECT is_read FROM alerts WHERE id = ?", Boolean.class, target)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT is_read FROM alerts WHERE id = ?", Boolean.class, other)).isFalse();
        Map<String, String> after = dbState();
        for (String t : before.keySet()) {
            if (!t.equals("alerts")) {
                assertThat(after.get(t)).as(t).isEqualTo(before.get(t));
            }
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM alerts", Integer.class)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 부작용

    @Test
    void listChangesNoData() {
        Login a = login("alert-readonly@example.com");
        long tx = csvTx(a.userId(), "ro", 10);
        anomaly(a.userId(), tx, 10, "2.600", BASE.plusSeconds(1));
        budget(a.userId(), LocalDate.parse("2019-09-01"), 2, 1, BASE);
        Map<String, String> before = dbState();
        assertThat(before.get("outbox_events")).isEmpty();
        for (String q : new String[] {"", "unreadOnly=true", "limit=1", "unreadOnly=false&limit=100"}) {
            assertThat(list(a, q).status()).isEqualTo(200);
        }
        assertThat(dbState()).isEqualTo(before);
    }
}
