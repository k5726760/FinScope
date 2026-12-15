package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * X13 오류 문구 개선 1-4·1-6·1-7 (2026-12-15 사용자 승인) 통합 테스트: 실제 HTTP 응답에서 문구만 바뀌고 상태·코드·field·reason·응답 형식,
 * 소유권(다른 사용자 리소스 비노출), 재삭제 204, 실패 요청의 데이터 불변이 그대로인지 확인한다.
 * <ul>
 *   <li>1-6 거래 조회·수정·삭제·분류 확정의 404: 없음·다른 사용자·삭제된 거래 모두 "거래 내역을 찾을 수 없습니다."</li>
 *   <li>1-7 업로드 상세 조회의 404: 없음·다른 사용자의 업로드 모두 "업로드 내역을 찾을 수 없습니다."</li>
 *   <li>1-4 IRREGULAR + payday의 필드 문구만 "비정기 소득이면 지급일을 입력하지 말아 주세요." (field·reason·상위 문구 그대로)</li>
 * </ul>
 */
class ErrorMessageX13IntegrationTest extends HttpApiTest {

    private static final String TX = "/api/v1/me/transactions";
    private static final String IMPORTS = "/api/v1/me/imports";
    private static final String PROFILE = "/api/v1/me/financial-profile";
    private static final String TX_MESSAGE = "거래 내역을 찾을 수 없습니다.";
    private static final String IMPORT_MESSAGE = "업로드 내역을 찾을 수 없습니다.";

    private String token;
    private long userId;
    private String otherToken;
    private long otherId;

    @BeforeEach
    void users() {
        token = signupVerifiedAndLogin("x13e-owner@example.com", "Passw0rd!demo");
        otherToken = signupVerifiedAndLogin("x13e-other@example.com", "Passw0rd!demo");
        userId = idOf("x13e-owner@example.com");
        otherId = idOf("x13e-other@example.com");
    }

    private long idOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long newManual(String tok, String date, long amount) {
        Res res = postJson(TX, json("transactedOn", date, "description", "전통시장 현금", "amount", amount, "txType", "EXPENSE",
                "category", "Groceries", "accountName", "Cash"), "Authorization", bearer(tok), "Idempotency-Key", UUID.randomUUID().toString());
        assertThat(res.status()).isEqualTo(201);
        return res.json().get("transaction").get("id").asLong();
    }

    private long insertImport(long uid) {
        return jdbcTemplate.queryForObject("INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status) "
                + "VALUES (?, 'KAGGLE_SAMPLE', 'x13.csv', repeat('c', 64), 'x13.csv', 'FAILED') RETURNING id", Long.class, uid);
    }

    private Map<String, Object> ledgerState() {
        return Map.of(
                "transactions", jdbcTemplate.queryForList("SELECT * FROM transactions ORDER BY id"),
                "users", jdbcTemplate.queryForList("SELECT id, ledger_version, analysis_version, token_version FROM users ORDER BY id"),
                "outbox", jdbcTemplate.queryForList("SELECT event_id, event_type, status FROM outbox_events ORDER BY id"),
                "imports", jdbcTemplate.queryForList("SELECT * FROM import_batches ORDER BY id"),
                "profiles", jdbcTemplate.queryForList("SELECT * FROM financial_profiles ORDER BY user_id"));
    }

    private static void assertNotFound(Res r, String message, String what) {
        assertThat(r.status()).as(what + " " + r.body()).isEqualTo(404);
        assertThat(r.json().get("code").asString()).as(what).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(r.json().get("message").asString()).as(what).isEqualTo(message);
        assertThat(r.json().propertyNames()).as(what).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
        assertThat(r.body()).as(what).doesNotContain("x13e-owner", "전통시장");
    }

    /** 거래 404 네 경로(조회·수정·삭제·분류 확정) */
    private List<Res> fourCalls(String tok, long id) {
        String v = "\"0\"";
        return List.of(
                get(TX + "/" + id, "Authorization", bearer(tok)),
                patchJson(TX + "/" + id, json("amount", 1), "Authorization", bearer(tok), "If-Match", v),
                delete(TX + "/" + id, "Authorization", bearer(tok)),
                patchJson(TX + "/" + id + "/expense-type", json("expenseType", "FIXED"), "Authorization", bearer(tok), "If-Match", v));
    }

    @Test
    void transactionNotFoundIsTheSameMessageForMissingOtherUsersAndNeverExposesTheRow() {
        long mine = newManual(token, "2019-09-10", 23_000);
        Map<String, Object> before = ledgerState();

        for (Res r : fourCalls(otherToken, mine)) {
            assertNotFound(r, TX_MESSAGE, "other user's transaction");
        }
        for (Res r : fourCalls(otherToken, 999_999)) {
            assertNotFound(r, TX_MESSAGE, "missing transaction");
        }

        assertThat(ledgerState()).isEqualTo(before);   // 실패한 요청은 아무것도 바꾸지 않는다
        assertThat(get(TX + "/" + mine, "Authorization", bearer(token)).status()).isEqualTo(200);   // 주인은 그대로 본다
    }

    @Test
    void deletedTransactionGetsTheSameMessageAndReDeleteIsStill204() {
        long id = newManual(token, "2019-09-10", 23_000);
        assertThat(delete(TX + "/" + id, "Authorization", bearer(token)).status()).isEqualTo(204);
        Map<String, Object> afterDelete = ledgerState();

        // 재삭제는 그대로 204 (멱등), 변화 없음
        assertThat(delete(TX + "/" + id, "Authorization", bearer(token)).status()).isEqualTo(204);
        assertThat(ledgerState()).isEqualTo(afterDelete);

        Res get = get(TX + "/" + id, "Authorization", bearer(token));
        Res patch = patchJson(TX + "/" + id, json("amount", 1), "Authorization", bearer(token), "If-Match", "\"1\"");
        Res type = patchJson(TX + "/" + id + "/expense-type", json("expenseType", "FIXED"), "Authorization", bearer(token),
                "If-Match", "\"1\"");
        Res missing = get(TX + "/999999", "Authorization", bearer(token));
        for (Res r : List.of(get, patch, type, missing)) {
            assertNotFound(r, TX_MESSAGE, "deleted or missing");
        }
        // 삭제된 거래와 없는 거래의 응답 본문은 traceId·timestamp 말고는 같다
        assertThat(get.json().get("message").asString()).isEqualTo(missing.json().get("message").asString());
        assertThat(ledgerState()).isEqualTo(afterDelete);
    }

    @Test
    void optimisticLockAndIfMatchErrorsAreUnchangedOnExistingTransactions() {
        long id = newManual(token, "2019-09-10", 23_000);
        Res stale = patchJson(TX + "/" + id, json("amount", 1), "Authorization", bearer(token), "If-Match", "\"7\"");
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        assertThat(stale.json().get("message").asString())
                .isEqualTo("최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.");
        Res noIfMatch = patchJson(TX + "/" + id, json("amount", 1), "Authorization", bearer(token));
        assertThat(noIfMatch.status()).isEqualTo(400);
        assertThat(noIfMatch.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(noIfMatch.json().get("errors").get(0).get("field").asString()).isEqualTo("If-Match");
    }

    @Test
    void importDetailNotFoundIsTheSameMessageForMissingAndOtherUsersUploads() {
        long mine = insertImport(userId);
        Map<String, Object> before = ledgerState();

        assertNotFound(get(IMPORTS + "/" + mine, "Authorization", bearer(otherToken)), IMPORT_MESSAGE, "other user's upload");
        assertNotFound(get(IMPORTS + "/999999", "Authorization", bearer(otherToken)), IMPORT_MESSAGE, "missing upload");
        assertNotFound(get(IMPORTS + "/999999", "Authorization", bearer(token)), IMPORT_MESSAGE, "missing upload (owner)");

        assertThat(get(IMPORTS + "/" + mine, "Authorization", bearer(token)).status()).isEqualTo(200);
        assertThat(get(IMPORTS, "Authorization", bearer(otherToken)).json().get("items").size()).isZero();
        assertThat(ledgerState()).isEqualTo(before);
        assertThat(otherId).isNotEqualTo(userId);
    }

    @Test
    void irregularPaydayHasTheNewFieldMessageAndEverythingElseIsUnchanged() {
        Map<String, Object> before = ledgerState();
        Res irregular = putJson(PROFILE, json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-01", "payCycle", "IRREGULAR",
                "payAmount", 0, "payday", 25, "payAnchorDate", null, "targetSavings", 0, "workDays", null), "Authorization", bearer(token));
        assertThat(irregular.status()).isEqualTo(400);
        assertThat(irregular.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        JsonNode e = irregular.json().get("errors");
        assertThat(e.size()).isEqualTo(1);
        assertThat(e.get(0).get("field").asString()).isEqualTo("payday");
        assertThat(e.get(0).get("reason").asString()).isEqualTo("must be null when payCycle is IRREGULAR");
        assertThat(e.get(0).get("message").asString()).isEqualTo("비정기 소득이면 지급일을 입력하지 말아 주세요.");

        // 같은 템플릿의 다른 주기·필드는 기존 문구, 상위 문구는 같은 종류의 오류와 같다
        Res none = putJson(PROFILE, json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-01", "payCycle", "NONE",
                "payAmount", 0, "payday", 25, "payAnchorDate", null, "targetSavings", 0, "workDays", null), "Authorization", bearer(token));
        assertThat(none.status()).isEqualTo(400);
        assertThat(none.json().get("errors").get(0).get("field").asString()).isEqualTo("payday");
        assertThat(none.json().get("errors").get(0).get("message").asString()).isEqualTo("급여 주기가 정기 소득 없음이면 급여일을 비워 주세요.");
        assertThat(irregular.json().get("message").asString()).isEqualTo(none.json().get("message").asString());

        Res anchor = putJson(PROFILE, json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-01", "payCycle", "IRREGULAR",
                "payAmount", 0, "payday", null, "payAnchorDate", "2019-09-27", "targetSavings", 0, "workDays", null),
                "Authorization", bearer(token));
        assertThat(anchor.status()).isEqualTo(400);
        assertThat(anchor.json().get("errors").get(0).get("message").asString()).isEqualTo("급여 주기가 비정기 소득이면 기준 지급일을 비워 주세요.");

        assertThat(ledgerState()).isEqualTo(before);   // 프로필이 만들어지지 않는다
    }
}
