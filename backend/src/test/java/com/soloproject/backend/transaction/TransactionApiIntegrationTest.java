package com.soloproject.backend.transaction;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.ledger.domain.RowFingerprintGenerator;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** 수동 거래·목록·분류 확정 (API §4.4~4.5, SPEC §2.4·§2.7·§3.0, AGENTS §9.1~9.3) — 실제 HTTP + 테스트 전용 DB */
class TransactionApiIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/transactions";

    @Autowired
    private LedgerQueries ledgerQueries;

    private String token;
    private long userId;
    private String otherToken;
    private long otherId;

    @BeforeEach
    void users() {
        token = signupVerifiedAndLogin("owner@example.com", "Passw0rd!demo");
        otherToken = signupVerifiedAndLogin("other@example.com", "Passw0rd!demo");
        userId = idOf("owner@example.com");
        otherId = idOf("other@example.com");
    }

    // ------------------------------------------------------------------ helpers

    private long idOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private static String cash(String date, long amount, String category) {
        return json("transactedOn", date, "description", "전통시장 현금", "amount", amount, "txType", "EXPENSE",
                "category", category, "accountName", "Cash");
    }

    private Res create(String tok, String key, String body) {
        return postJson(PATH, body, "Authorization", bearer(tok), "Idempotency-Key", key);
    }

    private long createdId(Res res) {
        return res.json().get("transaction").get("id").asLong();
    }

    private long newManual(String date, long amount) {
        Res res = create(token, UUID.randomUUID().toString(), cash(date, amount, "Groceries"));
        assertThat(res.status()).isEqualTo(201);
        return createdId(res);
    }

    private long ledgerVersion(long uid) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, uid);
    }

    private int events(String type) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = ?", Integer.class, type);
    }

    private long csvRow(long uid, String description, long amount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, account_name, expense_type, row_fingerprint)
                VALUES (?, 'CSV', DATE '2019-09-20', ?, lower(?), ?, 'EXPENSE', 'Music', 'Platinum Card', 'UNCLASSIFIED', ?)
                RETURNING id
                """, Long.class, uid, description, description, amount, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    // ================================================================== 수동 등록

    @Nested
    class Create {
        @Test
        void createsManualExpenseWithOutboxEventInSameTransaction() {
            Res res = create(token, "key-1", cash("2019-09-28", 23_000, "Groceries"));

            assertThat(res.status()).isEqualTo(201);
            long id = createdId(res);
            assertThat(res.header("Location")).isEqualTo(PATH + "/" + id);
            JsonNode tx = res.json().get("transaction");
            assertThat(tx.get("amount").asLong()).isEqualTo(23_000);
            assertThat(tx.get("source").asString()).isEqualTo("MANUAL");
            assertThat(tx.get("entryKind").asString()).isEqualTo("NORMAL");
            assertThat(tx.get("expenseType").asString()).isEqualTo("UNCLASSIFIED");
            assertThat(tx.get("isUserOverridden").asBoolean()).isFalse();
            assertThat(tx.get("isExcluded").asBoolean()).isFalse();
            assertThat(tx.get("isAnomaly").asBoolean()).isFalse();
            assertThat(tx.get("anomalyScore").isNull()).isTrue();
            assertThat(tx.get("editable").asBoolean()).isTrue();
            assertThat(tx.get("version").asLong()).isZero();
            assertThat(res.json().get("possibleDuplicates").size()).isZero();

            java.time.Instant keyCreatedAt = jdbcTemplate.queryForObject(
                    "SELECT created_at FROM idempotency_keys WHERE idem_key = 'key-1'", java.sql.Timestamp.class).toInstant();
            assertThat(jdbcTemplate.queryForObject("SELECT row_fingerprint FROM transactions WHERE id = ?", String.class, id))
                    .isEqualTo(RowFingerprintGenerator.manual(userId, "key-1", keyCreatedAt));
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT expires_at - created_at = interval '24 hours' FROM idempotency_keys", Boolean.class)).isTrue();
            assertThat(jdbcTemplate.queryForObject("SELECT normalized_description FROM transactions", String.class))
                    .isEqualTo("전통시장 현금");
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("ClassificationRequested")).isEqualTo(1);
            JsonNode payload = JSON.readTree(jdbcTemplate.queryForObject(
                    "SELECT payload::text FROM outbox_events", String.class));
            assertThat(payload.get("trigger").asString()).isEqualTo("MANUAL_CREATED");
            assertThat(payload.get("transaction_ids").get(0).asLong()).isEqualTo(id);
            assertThat(payload.get("affected").get(0).get("category").asString()).isEqualTo("Groceries");
            assertThat(jdbcTemplate.queryForObject("SELECT response_status FROM idempotency_keys", Integer.class))
                    .isEqualTo(201);
        }

        @Test
        void retransmissionWithSameKeyReturnsStoredResponseWithoutNewRowVersionOrEvent() {
            Res first = create(token, "key-1", cash("2019-09-28", 23_000, "Groceries"));
            Res again = create(token, "key-1", cash("2019-09-28", 23_000, "Groceries"));

            assertThat(again.status()).isEqualTo(201);
            assertThat(createdId(again)).isEqualTo(createdId(first));
            assertThat(again.json()).isEqualTo(first.json());
            assertThat(again.header("Location")).isEqualTo(first.header("Location"));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(1);
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("ClassificationRequested")).isEqualTo(1);
        }

        @Test
        void sameKeyWithDifferentRequestReturns409() {
            create(token, "key-1", cash("2019-09-28", 23_000, "Groceries"));
            Res reused = create(token, "key-1", cash("2019-09-28", 24_000, "Groceries"));

            assertThat(reused.status()).isEqualTo(409);
            assertThat(reused.json().get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(1);
        }

        @Test
        void keysAreScopedPerUser() {
            create(token, "shared-key", cash("2019-09-28", 23_000, "Groceries"));
            assertThat(create(otherToken, "shared-key", cash("2019-09-28", 99_000, "Groceries")).status()).isEqualTo(201);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(2);
        }

        @Test
        void sameTransactionWithDifferentKeysIsStoredTwiceAndFlaggedAsPossibleDuplicate() {
            long first = createdId(create(token, "key-1", cash("2019-09-28", 23_000, "Groceries")));
            Res second = create(token, "key-2", cash("2019-09-28", 23_000, "Groceries"));

            assertThat(second.status()).isEqualTo(201);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(2);
            assertThat(second.json().get("possibleDuplicates").get(0).asLong()).isEqualTo(first);
            assertThat(ledgerVersion(userId)).isEqualTo(2);
        }

        @Test
        void concurrentRequestsWithSameKeyStoreOneRowAndReturnSameResponse() {
            List<Res> results = concurrently(5, i -> create(token, "same-key", cash("2019-09-28", 23_000, "Groceries")));

            assertThat(results).extracting(Res::status).containsOnly(201);
            assertThat(results).extracting(r -> createdId(r)).containsOnly(createdId(results.get(0)));
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isEqualTo(1);
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("ClassificationRequested")).isEqualTo(1);
        }

        @Test
        void idempotencyKeyIsRequiredAndLimitedTo100Chars() {
            Res missing = postJson(PATH, cash("2019-09-28", 1, "Groceries"), "Authorization", bearer(token));
            assertThat(missing.status()).isEqualTo(400);
            assertThat(missing.json().get("errors").findValuesAsString("field")).containsExactly("Idempotency-Key");

            assertThat(create(token, "k".repeat(101), cash("2019-09-28", 1, "Groceries")).status()).isEqualTo(400);
            assertThat(create(token, "k".repeat(100), cash("2019-09-28", 1, "Groceries")).status()).isEqualTo(201);
        }

        @Test
        void validationErrors() {
            String tomorrow = LocalDate.now().plusDays(2).toString();
            record Case(String body, String field) {
            }
            for (Case c : List.of(
                    new Case(cash("2019-09-28", 0, "Groceries"), "amount"),
                    new Case(cash("2019-09-28", 1_000_000_000_000L, "Groceries"), "amount"),
                    new Case(cash(tomorrow, 1, "Groceries"), "transactedOn"),
                    new Case(cash("2019-09-28", 1, "Unknown"), "category"),
                    new Case(json("transactedOn", "2019-09-28", "description", " ", "amount", 1, "txType", "EXPENSE",
                            "category", "Groceries"), "description"),
                    new Case(json("transactedOn", "2019-09-28", "description", "x", "amount", 1, "txType", "TRANSFER",
                            "category", "Groceries"), "txType"))) {
                Res res = create(token, UUID.randomUUID().toString(), c.body());
                assertThat(res.status()).as(c.body()).isEqualTo(400);
                assertThat(res.json().get("errors").findValuesAsString("field")).as(c.body()).contains(c.field());
            }
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class)).isZero();
        }

        @Test
        void incomeHasNoExpenseTypeAndCardPaymentIsExcluded() {
            Res income = create(token, "k-income", json("transactedOn", "2019-09-27", "description", "Paycheck",
                    "amount", 2_690_000, "txType", "INCOME", "category", "Paycheck"));
            assertThat(income.json().get("transaction").get("expenseType").isNull()).isTrue();

            Res card = create(token, "k-card", cash("2019-09-27", 500_000, "Credit Card Payment"));
            JsonNode t = card.json().get("transaction");
            assertThat(t.get("isExcluded").asBoolean()).isTrue();
            assertThat(t.get("exclusionReason").asString()).isEqualTo("CARD_PAYMENT");
            assertThat(t.get("expenseType").isNull()).isTrue();
        }

        @Test
        void bodyUserIdIsRejectedAndWorksWithoutProfile() {
            // 본문의 userId는 받지 않는다(API §1.1). F7(2026-12-04) 전에는 무시하고 201, 이제는 400이고 거래·키·이벤트를 남기지 않는다
            String body = cash("2019-09-28", 23_000, "Groceries").replace("{", "{\"userId\":" + otherId + ",");
            Res rejected = create(token, "k", body);
            assertThat(rejected.status()).isEqualTo(400);
            assertThat(rejected.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class)).isZero();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();

            // 같은 키로 userId 없이 보내면 새 요청으로 처리되고 인증 주체의 거래가 된다
            assertThat(create(token, "k", cash("2019-09-28", 23_000, "Groceries")).status()).isEqualTo(201);
            assertThat(jdbcTemplate.queryForObject("SELECT user_id FROM transactions", Long.class)).isEqualTo(userId);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isZero();
        }
    }

    // ================================================================== 조회·소유권

    @Nested
    class Ownership {
        @Test
        void otherUsersTransactionIsNotFoundForGetPatchDeleteAndClassification() {
            long mine = newManual("2019-09-28", 23_000);
            String v = "\"0\"";

            for (Res res : new Res[] {
                    get(PATH + "/" + mine, "Authorization", bearer(otherToken)),
                    patchJson(PATH + "/" + mine, json("amount", 1), "Authorization", bearer(otherToken), "If-Match", v),
                    delete(PATH + "/" + mine, "Authorization", bearer(otherToken)),
                    patchJson(PATH + "/" + mine + "/expense-type", json("expenseType", "FIXED"),
                            "Authorization", bearer(otherToken), "If-Match", v)}) {
                assertThat(res.status()).isEqualTo(404);
                assertThat(res.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
                assertThat(res.json().get("message").asString()).isEqualTo("거래 내역을 찾을 수 없습니다.");   // X13 오류 문구 1-6 (이전 F4: 공통 문구)
            }
            // 존재하지 않는 거래도 같은 응답 (존재 여부를 드러내지 않음)
            assertThat(get(PATH + "/999999", "Authorization", bearer(otherToken)).json().get("code").asString())
                    .isEqualTo("RESOURCE_NOT_FOUND");
            // 원래 거래는 그대로
            assertThat(jdbcTemplate.queryForObject("SELECT amount_krw FROM transactions WHERE id = ?", Long.class, mine))
                    .isEqualTo(23_000);
            assertThat(jdbcTemplate.queryForObject("SELECT deleted_at IS NULL FROM transactions WHERE id = ?",
                    Boolean.class, mine)).isTrue();
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(ledgerVersion(otherId)).isZero();
        }

        @Test
        void otherUsersRowsNeverAppearInList() {
            newManual("2019-09-28", 23_000);
            Res list = get(PATH, "Authorization", bearer(otherToken));
            assertThat(list.status()).isEqualTo(200);
            assertThat(list.json().get("items").size()).isZero();
        }

        @Test
        void getReturnsEtag() {
            long id = newManual("2019-09-28", 23_000);
            Res res = get(PATH + "/" + id, "Authorization", bearer(token));
            assertThat(res.status()).isEqualTo(200);
            assertThat(res.header("ETag")).isEqualTo("\"0\"");
            assertThat(res.json().get("id").asLong()).isEqualTo(id);
        }
    }

    // ================================================================== 수정

    @Nested
    class Update {
        @Test
        void updateBumpsVersionsResetsAnalysisAndRecordsBeforeAndAfterRange() {
            long id = newManual("2019-09-28", 23_000);
            jdbcTemplate.update("UPDATE transactions SET expense_type = 'VARIABLE', is_anomaly = TRUE, "
                    + "anomaly_reason = 'Z_SCORE', anomaly_score = 3.1 WHERE id = ?", id); // 분석 결과가 있던 상태

            Res res = patchJson(PATH + "/" + id, json("amount", 2_300, "category", "Shopping", "transactedOn", "2019-09-20",
                    "description", "전통시장 현금 (오타 수정)"), "Authorization", bearer(token), "If-Match", "\"0\"");

            assertThat(res.status()).isEqualTo(200);
            assertThat(res.header("ETag")).isEqualTo("\"1\"");
            JsonNode t = res.json();
            assertThat(t.get("amount").asLong()).isEqualTo(2_300);
            assertThat(t.get("expenseType").asString()).isEqualTo("UNCLASSIFIED");
            assertThat(t.get("isAnomaly").asBoolean()).isFalse();
            assertThat(t.get("anomalyScore").isNull()).isTrue();
            assertThat(jdbcTemplate.queryForObject("SELECT anomaly_reason FROM transactions", String.class)).isNull();
            assertThat(jdbcTemplate.queryForObject("SELECT normalized_description FROM transactions", String.class))
                    .isEqualTo("전통시장 현금 오타 수정");
            assertThat(ledgerVersion(userId)).isEqualTo(2);
            assertThat(events("ClassificationRequested")).isEqualTo(2);
            JsonNode payload = JSON.readTree(jdbcTemplate.queryForObject(
                    "SELECT payload::text FROM outbox_events ORDER BY id DESC LIMIT 1", String.class));
            assertThat(payload.get("trigger").asString()).isEqualTo("MANUAL_UPDATED");
            assertThat(payload.get("affected").findValuesAsString("date")).containsExactly("2019-09-28", "2019-09-20");
            assertThat(payload.get("affected").findValuesAsString("category")).containsExactly("Groceries", "Shopping");
        }

        @Test
        void sameValuesKeepVersionLedgerAndEvents() {
            long id = newManual("2019-09-28", 23_000);
            Res res = patchJson(PATH + "/" + id, json("amount", 23_000, "category", "Groceries"),
                    "Authorization", bearer(token), "If-Match", "\"0\"");

            assertThat(res.status()).isEqualTo(200);
            assertThat(res.header("ETag")).isEqualTo("\"0\"");
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("ClassificationRequested")).isEqualTo(1);
        }

        @Test
        void userConfirmedTypeIsKeptForExpenseAndClearedWhenBecomingIncome() {
            long id = newManual("2019-09-28", 23_000);
            patchJson(PATH + "/" + id + "/expense-type", json("expenseType", "FIXED"),
                    "Authorization", bearer(token), "If-Match", "\"0\"");

            Res amountFix = patchJson(PATH + "/" + id, json("amount", 24_000), "Authorization", bearer(token),
                    "If-Match", "\"1\"");
            assertThat(amountFix.json().get("expenseType").asString()).isEqualTo("FIXED");
            assertThat(amountFix.json().get("isUserOverridden").asBoolean()).isTrue();

            Res toIncome = patchJson(PATH + "/" + id, json("txType", "INCOME", "category", "Paycheck"),
                    "Authorization", bearer(token), "If-Match", "\"2\"");
            assertThat(toIncome.status()).isEqualTo(200);
            assertThat(toIncome.json().get("expenseType").isNull()).isTrue();
            assertThat(toIncome.json().get("isUserOverridden").asBoolean()).isFalse();
            assertThat(toIncome.json().get("classificationReason").isNull()).isTrue();
        }

        @Test
        void ifMatchIsRequiredAndStaleVersionIsRejected() {
            long id = newManual("2019-09-28", 23_000);
            Res missing = patchJson(PATH + "/" + id, json("amount", 1), "Authorization", bearer(token));
            assertThat(missing.status()).isEqualTo(400);
            assertThat(missing.json().get("errors").findValuesAsString("field")).containsExactly("If-Match");

            Res stale = patchJson(PATH + "/" + id, json("amount", 1), "Authorization", bearer(token), "If-Match", "\"5\"");
            assertThat(stale.status()).isEqualTo(409);
            assertThat(stale.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
            assertThat(stale.json().get("message").asString())   // F12 수정 문구
                    .isEqualTo("최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.");
        }

        /** 삭제의 If-Match 불일치는 삭제 전용 문구 (2026-12-04 P6-7d 개선 F12). 코드·상태는 그대로, 거래는 지워지지 않는다 */
        @Test
        void staleDeleteUsesTheDeleteMessage() {
            long id = newManual("2019-09-28", 23_000);
            long before = ledgerVersion(userId);
            Res stale = delete(PATH + "/" + id, "Authorization", bearer(token), "If-Match", "\"5\"");
            assertThat(stale.status()).isEqualTo(409);
            assertThat(stale.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
            assertThat(stale.json().get("message").asString())
                    .isEqualTo("최신 데이터와 일치하지 않아 삭제할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.");
            assertThat(jdbcTemplate.queryForObject("SELECT deleted_at IS NULL FROM transactions WHERE id = ?", Boolean.class, id))
                    .isTrue();
            assertThat(ledgerVersion(userId)).isEqualTo(before);
        }

        @Test
        void invalidPatchFieldsReturn400() {
            long id = newManual("2019-09-28", 23_000);
            Res res = patchJson(PATH + "/" + id, json("amount", 0, "source", "CSV", "description", null),
                    "Authorization", bearer(token), "If-Match", "\"0\"");
            assertThat(res.status()).isEqualTo(400);
            assertThat(res.json().get("errors").findValuesAsString("field"))
                    .containsExactlyInAnyOrder("amount", "source", "description");
        }

        @Test
        void accountNameCanBeClearedWithNull() {
            long id = newManual("2019-09-28", 23_000);
            Res res = patchJson(PATH + "/" + id, json("accountName", null), "Authorization", bearer(token),
                    "If-Match", "\"0\"");
            assertThat(res.json().get("accountName").isNull()).isTrue();
            assertThat(res.json().get("version").asLong()).isEqualTo(1);
        }

        @Test
        void csvTransactionIsNotEditable() {
            long csv = csvRow(userId, "Spotify", 14_378);
            Res patch = patchJson(PATH + "/" + csv, json("amount", 1), "Authorization", bearer(token), "If-Match", "\"0\"");
            Res del = delete(PATH + "/" + csv, "Authorization", bearer(token));
            for (Res res : new Res[] {patch, del}) {
                assertThat(res.status()).isEqualTo(409);
                assertThat(res.json().get("code").asString()).isEqualTo("TRANSACTION_NOT_EDITABLE");
                assertThat(res.json().get("message").asString())   // F13
                        .isEqualTo("파일로 가져온 거래는 거래 정보를 수정하거나 삭제할 수 없습니다. 지출 분류는 변경할 수 있습니다.");
            }
            assertThat(ledgerVersion(userId)).isZero();
        }

        @Test
        void twoTabsEditingSameVersionOnlyOneSucceeds() {
            long id = newManual("2019-09-28", 23_000);
            List<Res> results = concurrently(2, i -> patchJson(PATH + "/" + id, json("amount", 1_000 + i),
                    "Authorization", bearer(token), "If-Match", "\"0\""));

            assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(200, 409);
            assertThat(jdbcTemplate.queryForObject("SELECT version FROM transactions", Long.class)).isEqualTo(1);
            assertThat(ledgerVersion(userId)).isEqualTo(2);
            assertThat(events("ClassificationRequested")).isEqualTo(2);
        }
    }

    // ================================================================== 삭제

    @Nested
    class Delete {
        @Test
        void softDeleteIsIdempotentAndRemovesRowFromListAggregatesAndObservedDays() {
            long id = newManual("2019-09-10", 23_000);
            LocalDate start = LocalDate.of(2019, 9, 1);
            LocalDate end = LocalDate.of(2019, 9, 30);
            assertThat(ledgerQueries.observedDays(userId, start, end)).isEqualTo(1);
            assertThat(ledgerQueries.activeExpenseTotal(userId, start, end)).isEqualTo(23_000);

            assertThat(delete(PATH + "/" + id, "Authorization", bearer(token)).status()).isEqualTo(204);
            assertThat(delete(PATH + "/" + id, "Authorization", bearer(token)).status()).isEqualTo(204);

            assertThat(get(PATH + "/" + id, "Authorization", bearer(token)).status()).isEqualTo(404);
            assertThat(patchJson(PATH + "/" + id, json("amount", 1), "Authorization", bearer(token), "If-Match", "\"1\"")
                    .status()).isEqualTo(404);
            assertThat(get(PATH + "?includeExcluded=true", "Authorization", bearer(token)).json().get("items").size())
                    .isZero();
            assertThat(ledgerQueries.observedDays(userId, start, end)).isZero();
            assertThat(ledgerQueries.activeExpenseTotal(userId, start, end)).isZero();

            assertThat(jdbcTemplate.queryForMap("SELECT is_excluded, exclusion_reason, is_anomaly, deleted_at IS NOT NULL AS d "
                    + "FROM transactions")).containsEntry("is_excluded", true)
                    .containsEntry("exclusion_reason", "MANUAL_DELETED").containsEntry("is_anomaly", false)
                    .containsEntry("d", true);
            assertThat(ledgerVersion(userId)).isEqualTo(2);              // 등록 1 + 삭제 1 (재삭제는 변화 없음)
            // P5 N1·D5: 삭제는 이웃 거래의 반복 결제 근거를 없앨 수 있어 분류 단계부터 시작한다 (재삭제는 이벤트 없음)
            assertThat(events("AnomalyCheckRequested")).isZero();
            assertThat(events("ClassificationRequested")).isEqualTo(2);  // 등록 1 + 삭제 1
            assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events "
                    + "WHERE event_type = 'ClassificationRequested' AND payload->>'trigger' = 'MANUAL_DELETED'", Integer.class))
                    .isEqualTo(1);
        }

        @Test
        void staleIfMatchOnDeleteReturns409() {
            long id = newManual("2019-09-10", 23_000);
            Res res = delete(PATH + "/" + id, "Authorization", bearer(token), "If-Match", "\"3\"");
            assertThat(res.status()).isEqualTo(409);
            assertThat(delete(PATH + "/" + id, "Authorization", bearer(token), "If-Match", "\"0\"").status()).isEqualTo(204);
        }
    }

    // ================================================================== 분류 확정

    @Nested
    class ExpenseType {
        @Test
        void confirmsCsvAndSimilarTransactionsOnceAndClearsAnomalyWhenNotVariable() {
            long target = csvRow(userId, "Spotify", 14_378);
            long similar = csvRow(userId, "Spotify", 14_378);
            csvRow(otherId, "Spotify", 14_378); // 다른 사용자 거래는 바뀌지 않아야 한다
            jdbcTemplate.update("UPDATE transactions SET expense_type = 'VARIABLE', is_anomaly = TRUE, "
                    + "anomaly_reason = 'Z_SCORE' WHERE id = ?", similar);

            Res res = patchJson(PATH + "/" + target + "/expense-type", json("expenseType", "FIXED", "applyToSimilar", true),
                    "Authorization", bearer(token), "If-Match", "\"0\"");

            assertThat(res.status()).isEqualTo(200);
            assertThat(res.json().get("updatedCount").asInt()).isEqualTo(2);
            assertThat(res.json().get("transaction").get("expenseType").asString()).isEqualTo("FIXED");
            assertThat(res.json().get("transaction").get("classificationReason").asString()).isEqualTo("USER_OVERRIDE");
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions WHERE user_id = ? "
                    + "AND expense_type = 'FIXED' AND is_user_overridden", Integer.class, userId)).isEqualTo(2);
            assertThat(jdbcTemplate.queryForObject("SELECT is_anomaly FROM transactions WHERE id = ?", Boolean.class,
                    similar)).isFalse();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions WHERE user_id = ? AND is_user_overridden",
                    Integer.class, otherId)).isZero();
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("AnomalyCheckRequested")).isEqualTo(1);

            Res again = patchJson(PATH + "/" + target + "/expense-type", json("expenseType", "FIXED", "applyToSimilar", true),
                    "Authorization", bearer(token), "If-Match", "\"1\"");
            assertThat(again.json().get("updatedCount").asInt()).isZero();
            assertThat(ledgerVersion(userId)).isEqualTo(1);
            assertThat(events("AnomalyCheckRequested")).isEqualTo(1);
        }

        @Test
        void incomeAndCardPaymentCannotBeClassified() {
            long income = createdId(create(token, "k-income", json("transactedOn", "2019-09-27", "description", "Paycheck",
                    "amount", 1, "txType", "INCOME", "category", "Paycheck")));
            long card = createdId(create(token, "k-card", cash("2019-09-27", 1, "Credit Card Payment")));
            for (long id : new long[] {income, card}) {
                Res res = patchJson(PATH + "/" + id + "/expense-type", json("expenseType", "FIXED"),
                        "Authorization", bearer(token), "If-Match", "\"0\"");
                assertThat(res.status()).isEqualTo(400);
                assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            }
        }
    }

    // ================================================================== 목록·카테고리

    @Nested
    class Listing {
        @Test
        void cursorPagesAreOrderedWithoutDuplicates() {
            List<Long> created = new ArrayList<>();
            for (int day = 1; day <= 5; day++) {
                created.add(newManual("2019-09-0" + day, 1_000L * day));
            }
            newManual("2019-09-05", 9_999); // 같은 날짜 → id로 정렬
            List<Long> seen = new ArrayList<>();
            String cursor = null;
            int pages = 0;
            do {
                Res res = get(PATH + "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor),
                        "Authorization", bearer(token));
                assertThat(res.status()).isEqualTo(200);
                res.json().get("items").forEach(i -> seen.add(i.get("id").asLong()));
                cursor = res.json().get("hasNext").asBoolean() ? res.json().get("nextCursor").asString() : null;
                if (cursor == null) {
                    assertThat(res.json().get("nextCursor").isNull()).isTrue();
                }
                pages++;
            } while (cursor != null);

            assertThat(pages).isEqualTo(3);
            assertThat(seen).hasSize(6).doesNotHaveDuplicates();
            List<String> dates = jdbcTemplate.queryForList(
                    "SELECT transacted_on::text FROM transactions ORDER BY transacted_on DESC, id DESC", String.class);
            List<Long> expected = jdbcTemplate.queryForList(
                    "SELECT id FROM transactions ORDER BY transacted_on DESC, id DESC", Long.class);
            assertThat(seen).containsExactlyElementsOf(expected);
            assertThat(dates.get(0)).isEqualTo("2019-09-05");
        }

        @Test
        void filtersAndValidation() {
            newManual("2019-09-01", 1_000);
            create(token, "k-income", json("transactedOn", "2019-09-02", "description", "Biweekly Paycheck",
                    "amount", 2_690_000, "txType", "INCOME", "category", "Paycheck"));
            create(token, "k-card", cash("2019-09-03", 5, "Credit Card Payment"));

            assertThat(get(PATH + "?txType=INCOME", "Authorization", bearer(token)).json().get("items").size()).isEqualTo(1);
            assertThat(get(PATH + "?q=BIWEEKLY", "Authorization", bearer(token)).json().get("items").size()).isEqualTo(1);
            // 기호만 있는 검색어는 정규화하면 비어 필터가 적용되지 않는다(LIKE 와일드카드로 해석되지 않음)
            assertThat(get(PATH + "?q=%25", "Authorization", bearer(token)).json().get("items").size()).isEqualTo(2);
            assertThat(get(PATH + "?q=bi%25", "Authorization", bearer(token)).json().get("items").size()).isEqualTo(1);
            assertThat(get(PATH + "?q=x", "Authorization", bearer(token)).json().get("items").size()).isZero();
            assertThat(get(PATH, "Authorization", bearer(token)).json().get("items").size()).isEqualTo(2);
            assertThat(get(PATH + "?includeExcluded=true", "Authorization", bearer(token)).json().get("items").size())
                    .isEqualTo(3);
            assertThat(get(PATH + "?from=2019-09-02&to=2019-09-02", "Authorization", bearer(token)).json().get("items")
                    .size()).isEqualTo(1);

            for (String bad : new String[] {"?limit=0", "?limit=101", "?cursor=not-base64!!", "?txType=TRANSFER",
                    "?from=2019-13-01"}) {
                Res res = get(PATH + bad, "Authorization", bearer(token));
                assertThat(res.status()).as(bad).isEqualTo(400);
                assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            }
            assertThat(get(PATH + "?cursor=bm90LWpzb24", "Authorization", bearer(token)).json().get("errors")
                    .findValuesAsString("field")).containsExactly("cursor");
        }

        @Test
        void categoriesArePublic() {
            Res res = get("/api/v1/categories");
            assertThat(res.status()).isEqualTo(200);
            assertThat(res.json().get("items").size()).isEqualTo(22);
            JsonNode utilities = null;
            for (JsonNode item : res.json().get("items")) {
                if (item.get("code").asString().equals("Utilities")) {
                    utilities = item;
                }
            }
            assertThat(utilities).isNotNull();
            assertThat(utilities.get("fixedByRule").asBoolean()).isTrue();
            assertThat(utilities.get("recurrenceExcluded").asBoolean()).isFalse();
            assertThat(utilities.get("displayName").asString()).isEqualTo("공과금");   // WU-D 표시 이름
            for (JsonNode item : res.json().get("items")) {
                assertThat(item.propertyNames()).containsExactly("code", "displayName", "fixedByRule", "recurrenceExcluded");
            }
        }
    }
}
