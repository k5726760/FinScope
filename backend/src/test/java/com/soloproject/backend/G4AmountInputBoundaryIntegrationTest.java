package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

/**
 * P6-7a G4: 프로필 {@code payAmount}·{@code targetSavings}와 거래 {@code amount}의 실제 HTTP 입력 경계 (API §1.2, SPEC §2.3).
 * <ul>
 *   <li>상한은 모든 필드 공통 999,999,999,999원. 최솟값은 필드마다 다르다: payAmount·targetSavings 0원, 거래 amount 1원.</li>
 *   <li>payAmount는 필수(null·생략 → 400), targetSavings는 선택(null·생략 → 0으로 저장), 거래 amount는 등록 필수·수정 선택.</li>
 *   <li>숫자가 아닌 값·Long 범위를 넘는 JSON 숫자는 본문을 읽을 수 없어 400 INVALID_REQUEST.</li>
 *   <li>거부된 요청은 프로필·거래·사용자 버전·outbox·멱등성 키를 바꾸지 않는다.</li>
 * </ul>
 * 소수·지수 표기·숫자 문자열·빈 문자열·불리언 금액: P6-7a에서 프로필 생성·수정과 거래 등록이 받아들이는 결함(1.5 → 1로 저장)을
 * 확인했고, 2026-12-02 후속 승인으로 두 요청 DTO의 금액 필드를 JSON 정수 토큰만 받도록 고쳤다
 * ({@code JsonIntegerAmountDeserializer}). 아래 "JSON 정수 토큰만 허용" 테스트 3건은 수정 전 실패(201·200)를 확인한 회귀 테스트다.
 */
class G4AmountInputBoundaryIntegrationTest extends HttpApiTest {

    private static final String PROFILE = "/api/v1/me/financial-profile";
    private static final String TX = "/api/v1/me/transactions";
    private static final long MAX = 999_999_999_999L;

    /** 숫자가 아닌 값과 Long 범위를 넘는 JSON 숫자 */
    private static final List<String> UNREADABLE = List.of("\"abc\"", "true", "[]", "{}", "9223372036854775808",
            "99999999999999999999999");

    /** JSON 정수 토큰이 아닌 금액 (수학적으로 정수와 같아도 소수·지수 표기는 거부, 문자열·불리언도 거부) — P6-7a 후속 */
    private static final List<String> NON_INTEGER_TOKENS = List.of("1.5", "100.0", "0.0", "1e2", "1E+2", "1e0",
            "\"100\"", "\"1.5\"", "\"\"", "true", "false");

    private String token;
    private long userId;

    @BeforeEach
    void login() {
        token = signupVerifiedAndLogin("g4@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'g4@example.com'", Long.class);
    }

    /** payAmount·targetSavings 중 field만 value(JSON 원문, "OMIT"이면 필드 생략)로 바꾼 MONTHLY 프로필 */
    private static String profile(String field, String value) {
        StringBuilder b = new StringBuilder(
                "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\",\"payday\":25");
        for (String f : new String[] {"payAmount", "targetSavings"}) {
            String v = f.equals(field) ? value : "1";
            if (!v.equals("OMIT")) {
                b.append(",\"").append(f).append("\":").append(v);
            }
        }
        return b.append('}').toString();
    }

    private Res putProfile(String body, String ifMatch) {
        return ifMatch == null ? putJson(PROFILE, body, "Authorization", bearer(token))
                : putJson(PROFILE, body, "Authorization", bearer(token), "If-Match", ifMatch);
    }

    /** 거부 전후 비교용: 프로필·거래·사용자 버전·outbox·멱등성 키 */
    private String state() {
        return String.join(" | ",
                jdbcTemplate.queryForList("SELECT row(p.*)::text FROM financial_profiles p ORDER BY user_id", String.class)
                        .toString(),
                jdbcTemplate.queryForList("SELECT row(t.*)::text FROM transactions t ORDER BY id", String.class).toString(),
                jdbcTemplate.queryForObject("SELECT ledger_version || '/' || analysis_version FROM users WHERE id = ?",
                        String.class, userId),
                jdbcTemplate.queryForList("SELECT row(o.*)::text FROM outbox_events o ORDER BY id", String.class).toString(),
                String.valueOf(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Long.class)));
    }

    private void assertRejected(Res res, String field) {
        assertThat(res.status()).as(res.body()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        if (field != null) {
            assertThat(res.json().get("errors").findValuesAsString("field")).as(res.body()).contains(field);
        }
    }

    private long stored(String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM financial_profiles WHERE user_id = ?", Long.class,
                userId);
    }

    // ================================================================== 프로필 생성

    @Test
    void profileCreateAcceptsZeroOneAndMaxForPayAmountAndTargetSavings() {
        for (String field : new String[] {"payAmount", "targetSavings"}) {
            String column = field.equals("payAmount") ? "pay_amount" : "target_savings";
            for (long v : new long[] {0, 1, MAX}) {
                jdbcTemplate.update("DELETE FROM outbox_events");
                jdbcTemplate.update("DELETE FROM financial_profiles");
                Res res = putProfile(profile(field, Long.toString(v)), null);
                assertThat(res.status()).as(field + "=" + v).isEqualTo(201);
                assertThat(res.json().get(field).asLong()).isEqualTo(v);
                assertThat(stored(column)).isEqualTo(v);
            }
        }
    }

    @Test
    void profileCreateRejectsOutOfRangeNullOmittedAndUnreadableAmountsWithoutStoringAnything() {
        String before = state();
        for (String field : new String[] {"payAmount", "targetSavings"}) {
            assertRejected(putProfile(profile(field, "-1"), null), field);
            assertRejected(putProfile(profile(field, Long.toString(MAX + 1)), null), field);
            for (String v : UNREADABLE) {
                assertRejected(putProfile(profile(field, v), null), null);
            }
        }
        // payAmount는 필수
        assertRejected(putProfile(profile("payAmount", "null"), null), "payAmount");
        assertRejected(putProfile(profile("payAmount", "OMIT"), null), "payAmount");
        assertThat(state()).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }

    @Test
    void profileTargetSavingsNullOrOmittedIsStoredAsZero() {
        for (String v : new String[] {"null", "OMIT"}) {
            jdbcTemplate.update("DELETE FROM outbox_events");
            jdbcTemplate.update("DELETE FROM financial_profiles");
            Res res = putProfile(profile("targetSavings", v), null);
            assertThat(res.status()).as(v).isEqualTo(201);
            assertThat(res.json().get("targetSavings").asLong()).isZero();
            assertThat(stored("target_savings")).isZero();
        }
    }

    // ================================================================== 프로필 수정 (If-Match)

    @Test
    void profileUpdateAppliesBoundaryValuesAndRejectsInvalidOnesWithoutChangingStateOrVersion() {
        assertThat(putProfile(profile("x", "1"), null).status()).isEqualTo(201);
        for (String field : new String[] {"payAmount", "targetSavings"}) {
            String column = field.equals("payAmount") ? "pay_amount" : "target_savings";
            for (long v : new long[] {0, MAX, 1}) {
                String etag = get(PROFILE, "Authorization", bearer(token)).header("ETag");
                Res ok = putProfile(profile(field, Long.toString(v)), etag);
                assertThat(ok.status()).as(field + "=" + v).isEqualTo(200);
                assertThat(stored(column)).isEqualTo(v);
                assertThat(ok.header("ETag")).isNotEqualTo(etag);   // 실제 변경 → 버전 증가
            }
            String etag = get(PROFILE, "Authorization", bearer(token)).header("ETag");
            String before = state();
            assertRejected(putProfile(profile(field, "-1"), etag), field);
            assertRejected(putProfile(profile(field, Long.toString(MAX + 1)), etag), field);
            for (String v : UNREADABLE) {
                assertRejected(putProfile(profile(field, v), etag), null);
            }
            if (field.equals("payAmount")) {
                assertRejected(putProfile(profile(field, "null"), etag), field);
                assertRejected(putProfile(profile(field, "OMIT"), etag), field);
            }
            assertThat(state()).as(field).isEqualTo(before);
            assertThat(get(PROFILE, "Authorization", bearer(token)).header("ETag")).isEqualTo(etag);
        }
    }

    // ================================================================== JSON 정수 토큰만 허용 (P6-7a 후속, API §1.2)

    /** currentBalance·payAmount·targetSavings 중 field만 value(JSON 원문)로 바꾼 MONTHLY 프로필 */
    private static String profile3(String field, String value) {
        StringBuilder b = new StringBuilder("{\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\",\"payday\":25");
        for (String f : new String[] {"currentBalance", "payAmount", "targetSavings"}) {
            b.append(",\"").append(f).append("\":").append(f.equals(field) ? value : "7");
        }
        return b.append('}').toString();
    }

    private void assertUnreadable(Res res, String requestId) {
        assertThat(res.status()).as(res.body()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(res.json().get("traceId").asString()).isEqualTo(requestId);
        assertThat(res.header("X-Request-Id")).isEqualTo(requestId);
        assertThat(res.body()).doesNotContain("Exception", "jackson", "java.", "at com.", "Long");
    }

    @Test
    void profileCreateRejectsNonIntegerAmountTokensForEveryAmountFieldWithoutStoringAnything() {
        String before = state();
        int k = 0;
        for (String field : new String[] {"currentBalance", "payAmount", "targetSavings"}) {
            for (String v : NON_INTEGER_TOKENS) {
                String rid = "g4-pc-" + k++;
                assertUnreadable(putJson(PROFILE, profile3(field, v), "Authorization", bearer(token), "X-Request-Id", rid),
                        rid);
            }
        }
        assertThat(state()).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isZero();
        // 같은 필드에 JSON 정수는 그대로 받는다
        Res ok = putProfile(profile3("currentBalance", "0"), null);
        assertThat(ok.status()).isEqualTo(201);
        assertThat(stored("current_balance")).isZero();
    }

    @Test
    void profileUpdateRejectsNonIntegerAmountTokensWithoutChangingStateVersionOrEtag() {
        assertThat(putProfile(profile3("x", "7"), null).status()).isEqualTo(201);
        String etag = get(PROFILE, "Authorization", bearer(token)).header("ETag");
        String before = state();
        int k = 0;
        for (String field : new String[] {"currentBalance", "payAmount", "targetSavings"}) {
            for (String v : NON_INTEGER_TOKENS) {
                String rid = "g4-pu-" + k++;
                assertUnreadable(putJson(PROFILE, profile3(field, v), "Authorization", bearer(token), "If-Match", etag,
                        "X-Request-Id", rid), rid);
            }
        }
        assertThat(state()).isEqualTo(before);   // 1.5 → 1 같은 절삭 저장 없음, 버전·outbox 그대로
        assertThat(get(PROFILE, "Authorization", bearer(token)).header("ETag")).isEqualTo(etag);
        // 정상 정수 수정은 그대로 적용되고 버전이 오른다
        Res ok = putProfile(profile3("payAmount", "8"), etag);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.header("ETag")).isNotEqualTo(etag);
        assertThat(stored("pay_amount")).isEqualTo(8);
    }

    @Test
    void transactionCreateRejectsNonIntegerAmountTokensWithoutStoringAnything() {
        String before = state();
        int k = 0;
        for (String v : NON_INTEGER_TOKENS) {
            String rid = "g4-tc-" + k;
            assertUnreadable(postJson(TX, tx(v), "Authorization", bearer(token), "Idempotency-Key", "g4-nonint-" + k++,
                    "X-Request-Id", rid), rid);
        }
        assertThat(state()).isEqualTo(before);   // 거래·ledger_version·outbox·멱등성 키 모두 그대로
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
        // 같은 키로 정수 금액을 다시 보내면 정상 등록된다(거부된 요청이 키를 남기지 않음)
        Res ok = postJson(TX, tx("100"), "Authorization", bearer(token), "Idempotency-Key", "g4-nonint-0");
        assertThat(ok.status()).isEqualTo(201);
        assertThat(ok.json().get("transaction").get("amount").asLong()).isEqualTo(100);
    }

    // ================================================================== 거래 amount

    private String tx(String amount) {
        return "{\"transactedOn\":\"2019-09-28\",\"description\":\"x\",\"txType\":\"EXPENSE\",\"category\":\"Groceries\""
                + (amount.equals("OMIT") ? "" : ",\"amount\":" + amount) + "}";
    }

    @Test
    void transactionCreateAcceptsOneAndMaxAndRejectsInvalidAmountsWithoutStoringAnything() {
        int k = 0;
        for (long v : new long[] {1, MAX}) {
            Res res = postJson(TX, tx(Long.toString(v)), "Authorization", bearer(token), "Idempotency-Key", "g4-ok-" + v);
            assertThat(res.status()).as("amount=" + v).isEqualTo(201);
            assertThat(res.json().get("transaction").get("amount").asLong()).isEqualTo(v);
        }
        String before = state();
        for (String v : new String[] {"-1", "0", Long.toString(MAX + 1), "null", "OMIT"}) {
            assertRejected(postJson(TX, tx(v), "Authorization", bearer(token), "Idempotency-Key", "g4-bad-" + k++), "amount");
        }
        for (String v : UNREADABLE) {
            assertRejected(postJson(TX, tx(v), "Authorization", bearer(token), "Idempotency-Key", "g4-bad-" + k++), null);
        }
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void transactionPatchAppliesBoundaryValuesAndRejectsInvalidAmountsWithoutChangingState() {
        Res created = postJson(TX, tx("23000"), "Authorization", bearer(token), "Idempotency-Key", "g4-patch");
        long id = created.json().get("transaction").get("id").asLong();
        for (long v : new long[] {MAX, 1}) {
            String etag = get(TX + "/" + id, "Authorization", bearer(token)).header("ETag");
            Res ok = patchJson(TX + "/" + id, json("amount", v), "Authorization", bearer(token), "If-Match", etag);
            assertThat(ok.status()).as("amount=" + v).isEqualTo(200);
            assertThat(jdbcTemplate.queryForObject("SELECT amount_krw FROM transactions WHERE id = ?", Long.class, id))
                    .isEqualTo(v);
        }
        String etag = get(TX + "/" + id, "Authorization", bearer(token)).header("ETag");
        String before = state();
        for (String v : new String[] {"-1", "0", Long.toString(MAX + 1), "null"}) {
            assertRejected(patchJson(TX + "/" + id, "{\"amount\":" + v + "}", "Authorization", bearer(token), "If-Match",
                    etag), "amount");
        }
        for (String v : UNREADABLE) {
            assertRejected(patchJson(TX + "/" + id, "{\"amount\":" + v + "}", "Authorization", bearer(token), "If-Match",
                    etag), null);
        }
        // 수정에서는 소수·숫자 문자열도 거부된다(등록과 다름 — 클래스 주석)
        for (String v : new String[] {"1.5", "1.0", "1e3", "\"100\""}) {
            assertRejected(patchJson(TX + "/" + id, "{\"amount\":" + v + "}", "Authorization", bearer(token), "If-Match",
                    etag), null);
        }
        assertThat(state()).isEqualTo(before);
        assertThat(get(TX + "/" + id, "Authorization", bearer(token)).header("ETag")).isEqualTo(etag);
    }
}
