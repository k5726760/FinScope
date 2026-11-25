package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * 워커 적재 결과 (SPEC §2.2~2.5, AGENTS §9.1 수집·환불, §9.3 시나리오). 테스트 전용 DB, 가짜 fixture.
 */
class ImportLoadIntegrationTest extends ImportTestSupport {

    private static final String EMAIL = "load@example.com";

    private Map<String, Object> tx(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM transactions WHERE id = ?", id);
    }

    private long txId(long userId, String description, String entryKind) {
        return jdbcTemplate.queryForObject("SELECT id FROM transactions WHERE user_id = ? AND description = ? "
                + "AND entry_kind = ? ORDER BY id LIMIT 1", Long.class, userId, description, entryKind);
    }

    private String storedWarnings(long importId) {
        return jdbcTemplate.queryForObject("SELECT warnings::text FROM import_batches WHERE id = ?", String.class,
                importId);
    }

    private List<Map<String, Object>> events(long userId) {
        return jdbcTemplate.queryForList("SELECT event_type, aggregate_type, aggregate_id, payload::text AS payload "
                + "FROM outbox_events WHERE user_id = ? ORDER BY id", userId);
    }

    @Nested
    class Loading {

        @Test
        void loadsRowsWithConversionExclusionVersionAndOneEvent() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            JsonNode v = processKaggle(token, kaggle(
                    "1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card",
                    "1/3/2018,Credit Card Payment,754.09,debit,Credit Card Payment,Checking",
                    "1/12/2018,Biweekly Paycheck,2000,credit,Paycheck,Checking"));
            assertThat(v.get("status").asString()).isEqualTo("COMPLETED");
            assertThat(v.get("totalRows").asInt()).isEqualTo(3);
            assertThat(v.get("insertedCount").asInt()).isEqualTo(3);
            assertThat(v.get("skippedDuplicateCount").asInt()).isZero();
            assertThat(v.get("periodStart").asString()).isEqualTo("2018-01-01");
            assertThat(v.get("periodEnd").asString()).isEqualTo("2018-01-12");
            assertThat(v.get("completedAt").asString()).endsWith("+09:00");

            Map<String, Object> amazon = tx(txId(userId, "Amazon", "NORMAL"));
            assertThat(amazon.get("amount_krw")).isEqualTo(14943L);
            assertThat(amazon.get("original_currency")).isEqualTo("USD");
            assertThat(amazon.get("source")).isEqualTo("CSV");
            assertThat(amazon.get("expense_type")).isEqualTo("UNCLASSIFIED");
            assertThat(amazon.get("import_id")).isEqualTo(v.get("importId").asLong());
            Map<String, Object> payment = tx(txId(userId, "Credit Card Payment", "NORMAL"));
            assertThat(payment.get("is_excluded")).isEqualTo(true);
            assertThat(payment.get("exclusion_reason")).isEqualTo("CARD_PAYMENT");
            assertThat(payment.get("expense_type")).isNull();
            assertThat(tx(txId(userId, "Biweekly Paycheck", "NORMAL")).get("expense_type")).isNull();

            assertThat(ledgerVersion(userId)).isEqualTo(1);
            List<Map<String, Object>> ev = events(userId);
            assertThat(ev).hasSize(1);
            assertThat(ev.getFirst().get("event_type")).isEqualTo("ClassificationRequested");
            assertThat(ev.getFirst().get("aggregate_type")).isEqualTo("IMPORT_BATCH");
            assertThat((String) ev.getFirst().get("payload")).contains("\"import_id\": " + v.get("importId").asLong())
                    .contains("\"coverage_expanded\": true");
            assertThat(jdbcTemplate.queryForObject("SELECT claim_token IS NULL AND locked_until IS NULL "
                    + "FROM import_batches WHERE id = ?", Boolean.class, v.get("importId").asLong())).isTrue();
        }

        @Test
        void reorderedSameRowsAreAllDuplicatesAndChangeNothing() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            String a = "1/1/2018,Coffee,5,debit,Coffee Shops,X", b = "1/2/2018,Gas,40,debit,Gas & Fuel,X";
            processKaggle(token, kaggle(a, b, a));
            long version = ledgerVersion(userId);
            int events = outboxCount(userId);
            JsonNode again = processKaggle(token, kaggle(b, a, a));   // 행 순서만 다른 파일 (해시 다름)
            assertThat(again.get("status").asString()).isEqualTo("COMPLETED");
            assertThat(again.get("insertedCount").asInt()).isZero();
            assertThat(again.get("skippedDuplicateCount").asInt()).isEqualTo(3);
            assertThat(txCount(userId)).isEqualTo(3);
            assertThat(ledgerVersion(userId)).isEqualTo(version);   // 전부 중복 + 수집 기간 그대로 → 버전·이벤트 없음 (G2)
            assertThat(outboxCount(userId)).isEqualTo(events);
        }

        @Test
        void overlappingPeriodInsertsOnlyNewDays() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            processKaggle(token, kaggle("1/1/2018,A,1,debit,Shopping,X", "1/2/2018,B,2,debit,Shopping,X",
                    "1/3/2018,C,3,debit,Shopping,X"));
            JsonNode v = processKaggle(token, kaggle("1/2/2018,B,2,debit,Shopping,X", "1/3/2018,C,3,debit,Shopping,X",
                    "1/4/2018,D,4,debit,Shopping,X", "1/5/2018,E,5,debit,Shopping,X"));
            assertThat(v.get("insertedCount").asInt()).isEqualTo(2);
            assertThat(v.get("skippedDuplicateCount").asInt()).isEqualTo(2);
            assertThat(txCount(userId)).isEqualTo(5);
            assertThat(ledgerVersion(userId)).isEqualTo(2);
            assertThat(outboxCount(userId)).isEqualTo(2);
        }

        @Test
        void coverageExpansionAloneBumpsVersionAndRecordsEvent() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            processKaggle(token, kaggle("1/1/2018,A,1,debit,Shopping,X", "1/2/2018,B,2,debit,Shopping,X"));
            processKaggle(token, kaggle("1/9/2018,C,3,debit,Shopping,X", "1/10/2018,D,4,debit,Shopping,X"));
            long version = ledgerVersion(userId);
            // 두 행 모두 중복이지만 수집 기간 [1/2, 1/9]는 기존 합집합(1/1~1/2, 1/9~1/10)에 다 들어가지 않는다
            JsonNode v = processKaggle(token, kaggle("1/2/2018,B,2,debit,Shopping,X", "1/9/2018,C,3,debit,Shopping,X"));
            assertThat(v.get("insertedCount").asInt()).isZero();
            assertThat(ledgerVersion(userId)).isEqualTo(version + 1);
            assertThat((String) events(userId).getLast().get("payload")).contains("\"coverage_expanded\": true")
                    .contains("\"inserted_count\": 0");
        }

        @Test
        void sameAmountSeparateTransactionsAndDocumentedOccurrenceLimit() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            String coffee = "1/1/2018,Coffee,5,debit,Coffee Shops,X";
            assertThat(processKaggle(token, kaggle(coffee, coffee)).get("insertedCount").asInt()).isEqualTo(2);
            // 한계(SPEC §2.4): 같은 날 같은 결제가 1건만 든 겹치는 파일은 index 0으로 기존 행과 같다고 본다
            JsonNode partial = processKaggle(token, kaggle(coffee, "1/2/2018,Other,1,debit,Shopping,X"));
            assertThat(partial.get("insertedCount").asInt()).isEqualTo(1);
            assertThat(partial.get("skippedDuplicateCount").asInt()).isEqualTo(1);
            assertThat(txCount(userId)).isEqualTo(3);
        }

        @Test
        void sameUsdRowsWithDifferentRateAreDuplicates() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            processKaggle(token, kaggle("1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card"));
            JsonNode v = uploadAndProcess(token, kaggle("1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card",
                    "1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card"), "KAGGLE_SAMPLE", "1300");
            assertThat(v.get("insertedCount").asInt()).isEqualTo(1);   // 두 번째(index 1)만 새 거래
            assertThat(v.get("exchangeRate").asString()).isEqualTo("1300");
            assertThat(txCount(userId)).isEqualTo(2);
        }

        @Test
        void cp949DomesticFileLoads() {
            String token = login(EMAIL);
            JsonNode v = processCard(token, card(CsvCharsets.CP949, "2026-11-01,신한카드,김밥천국,\"8,000\",일반음식점,N"));
            assertThat(v.get("status").asString()).isEqualTo("COMPLETED");
            assertThat(v.get("exchangeRate").isNull()).isTrue();
            Map<String, Object> row = tx(txId(userId(EMAIL), "김밥천국", "NORMAL"));
            assertThat(row.get("amount_krw")).isEqualTo(8000L);
            assertThat(row.get("original_currency")).isNull();
            assertThat(row.get("category")).isEqualTo("Restaurants");
        }
    }

    @Nested
    class Failures {

        @Test
        void exactlyHalfFailedRowsStillCompletes() {
            String token = login(EMAIL);
            JsonNode v = processKaggle(token, kaggle("1/1/2018,A,1,debit,Shopping,X", "bad,B,1,debit,Shopping,X"));
            assertThat(v.get("status").asString()).isEqualTo("COMPLETED");
            assertThat(v.get("insertedCount").asInt()).isEqualTo(1);
            assertThat(v.get("failedCount").asInt()).isEqualTo(1);
            assertThat(v.get("failedRows").get(0).get("row").asInt()).isEqualTo(2);
            assertThat(v.get("failedRows").get(0).get("reason").asString()).isEqualTo("INVALID_DATE");
        }

        @Test
        void moreThanHalfFailedRowsLoadsNothing() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            JsonNode v = processKaggle(token, kaggle("1/1/2018,A,1,debit,Shopping,X", "bad,B,1,debit,Shopping,X",
                    "1/1/2018,C,1,debit,Pets,X"));
            assertThat(v.get("status").asString()).isEqualTo("FAILED");
            assertThat(v.get("errorMessage").asString()).isEqualTo("FAILURE_RATE_EXCEEDED");
            assertThat(v.get("failedCount").asInt()).isEqualTo(2);
            assertThat(v.get("failedRows")).hasSize(2);
            assertThat(v.get("insertedCount").asInt()).isZero();
            assertThat(txCount(userId)).isZero();
            assertThat(ledgerVersion(userId)).isZero();
            assertThat(outboxCount(userId)).isZero();
            // 실패한 파일은 다시 올릴 수 있다 (uq_import_completed_file은 COMPLETED만)
            assertThat(uploadKaggle(token, UUID.randomUUID().toString(), "f.csv", kaggle("1/1/2018,A,1,debit,Shopping,X",
                    "bad,B,1,debit,Shopping,X", "1/1/2018,C,1,debit,Pets,X"), "1345").status()).isEqualTo(202);
        }

        @Test
        void headerOnlyFileFailsWithNoDataRows() {
            String token = login(EMAIL);
            JsonNode v = processKaggle(token, kaggle());
            assertThat(v.get("status").asString()).isEqualTo("FAILED");
            assertThat(v.get("errorMessage").asString()).isEqualTo("NO_DATA_ROWS");
            assertThat(v.get("totalRows").asInt()).isZero();
        }

        @Test
        void failedRowsAreCappedAt100ButCountedInFull() {
            String token = login(EMAIL);
            List<String> rows = new ArrayList<>();
            for (int i = 0; i < 150; i++) {
                rows.add("1/1/2018,Ok" + i + ",1,debit,Shopping,X");
                rows.add("bad,Bad" + i + ",1,debit,Shopping,X");
            }
            JsonNode v = processKaggle(token, kaggle(rows.toArray(String[]::new)));
            assertThat(v.get("status").asString()).isEqualTo("COMPLETED");   // 정확히 50%
            assertThat(v.get("failedCount").asInt()).isEqualTo(150);
            assertThat(v.get("failedRows")).hasSize(100);
            assertThat(v.get("failedRows").get(0).get("row").asInt()).isEqualTo(2);
        }
    }

    @Nested
    class FutureDates {

        @Test
        void referenceDateIsAcceptanceKstDateEvenIfWorkerRunsAfterMidnight() {
            clock.set(Instant.parse("2026-11-25T14:59:59Z"));          // KST 2026-11-25 23:59:59
            String token = login(EMAIL);
            Res r = uploadKaggle(token, UUID.randomUUID().toString(), "f.csv", kaggle(
                    "11/25/2026,Today,1,debit,Shopping,X", "11/26/2026,Tomorrow,1,debit,Shopping,X"), "1345");
            clock.advance(Duration.ofSeconds(2));                       // 워커는 KST 11-26 00:00:01에 실행
            drain();
            JsonNode v = view(token, r.json().get("importId").asLong());
            assertThat(v.get("status").asString()).isEqualTo("COMPLETED");
            assertThat(v.get("insertedCount").asInt()).isEqualTo(1);
            assertThat(v.get("failedRows").get(0).get("reason").asString()).isEqualTo("FUTURE_DATE");
            assertThat(v.get("failedRows").get(0).get("row").asInt()).isEqualTo(2);
            assertThat(v.get("periodEnd").asString()).isEqualTo("2026-11-25");   // 미래 날짜로 늘어나지 않음
        }

        @Test
        void afterKstMidnightTheNewDayIsAllowed() {
            clock.set(Instant.parse("2026-11-25T15:00:00Z"));          // KST 2026-11-26 00:00:00
            String token = login(EMAIL);
            JsonNode v = processKaggle(token, kaggle("11/26/2026,Today,1,debit,Shopping,X",
                    "11/27/2026,Tomorrow,1,debit,Shopping,X"));
            assertThat(v.get("insertedCount").asInt()).isEqualTo(1);
            assertThat(v.get("periodEnd").asString()).isEqualTo("2026-11-26");
        }

        @Test
        void allFutureRowsMoreThanHalfFailsWholeFile() {
            String token = login(EMAIL);
            JsonNode v = processKaggle(token, kaggle("11/26/2026,A,1,debit,Shopping,X", "12/1/2026,B,1,debit,Shopping,X",
                    "11/25/2026,C,1,debit,Shopping,X"));
            assertThat(v.get("status").asString()).isEqualTo("FAILED");
            assertThat(v.get("errorMessage").asString()).isEqualTo("FAILURE_RATE_EXCEEDED");
        }
    }

    @Nested
    class Refunds {

        @Test
        void fullRefundInSameFileMatchesAndExcludesOriginal() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            JsonNode v = processCard(token, card("2026-11-01,카드A,가게,10000,일반음식점,N",
                    "2026-11-03,카드A,가게,-10000,일반음식점,Y"));
            assertThat(v.get("warnings").isEmpty()).isTrue();
            Map<String, Object> original = tx(txId(userId, "가게", "NORMAL"));
            Map<String, Object> refund = tx(txId(userId, "가게", "REFUND"));
            assertThat(refund.get("refund_of_id")).isEqualTo(original.get("id"));
            assertThat(refund.get("exclusion_reason")).isEqualTo("REFUND_MATCHED");
            assertThat(refund.get("expense_type")).isNull();
            assertThat(original.get("is_excluded")).isEqualTo(true);
            assertThat(original.get("exclusion_reason")).isEqualTo("REFUND_MATCHED");
            assertThat(original.get("expense_type")).isEqualTo("UNCLASSIFIED");   // 분류는 유지
            assertThat(original.get("is_anomaly")).isEqualTo(false);
        }

        @Test
        void picksMostRecentCandidateAndReportsUnmatchedReasonsWithRowNumbers() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            JsonNode v = processCard(token, card(
                    "2026-11-01,카드A,가게,10000,일반음식점,N",   // 1
                    "2026-11-05,카드A,가게,10000,일반음식점,N",   // 2 가장 최근 → 매칭
                    "2026-11-06,카드A,가게,-10000,일반음식점,Y",  // 3 매칭 (2)
                    "2026-11-07,카드A,가게,-10000,일반음식점,Y",  // 4 매칭 (1)
                    "2026-11-08,카드A,가게,-10000,일반음식점,Y",  // 5 같은 금액 후보 모두 연결됨 → ALREADY_REFUNDED
                    "2026-11-08,카드A,가게,-3000,일반음식점,Y",   // 6 부분 환불 → AMOUNT_MISMATCH
                    "2026-11-08,카드B,다른가게,-500,일반음식점,Y"));// 7 → ORIGINAL_NOT_FOUND
            JsonNode w = v.get("warnings");
            assertThat(w).hasSize(3);
            assertThat(w.get(0).get("row").asInt()).isEqualTo(5);
            assertThat(w.get(0).get("reason").asString()).isEqualTo("ALREADY_REFUNDED");
            assertThat(w.get(1).get("reason").asString()).isEqualTo("AMOUNT_MISMATCH");
            assertThat(w.get(2).get("reason").asString()).isEqualTo("ORIGINAL_NOT_FOUND");
            assertThat(w.get(0).has("refundTransactionId")).isFalse();             // 내부 식별자는 API에 없음
            assertThat(storedWarnings(v.get("importId").asLong())).contains("refundTransactionId")
                    .contains("\"totalCount\": 3");
            Long recent = jdbcTemplate.queryForObject("SELECT id FROM transactions WHERE user_id = ? AND "
                    + "transacted_on = '2026-11-05' AND entry_kind = 'NORMAL'", Long.class, userId);
            Long firstRefundLink = jdbcTemplate.queryForObject("SELECT refund_of_id FROM transactions WHERE user_id = ? "
                    + "AND transacted_on = '2026-11-06' AND entry_kind = 'REFUND'", Long.class, userId);
            assertThat(firstRefundLink).isEqualTo(recent);
        }

        @Test
        void laterOriginalRematchesAndRemovesEarlierWarningAtomically() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            JsonNode first = processCard(token, card("2026-11-10,카드A,가게,-7000,일반음식점,Y"));
            assertThat(first.get("warnings").get(0).get("reason").asString()).isEqualTo("ORIGINAL_NOT_FOUND");
            long version = ledgerVersion(userId);

            JsonNode second = processCard(token, card("2026-11-02,카드A,가게,7000,일반음식점,N"));
            assertThat(second.get("insertedCount").asInt()).isEqualTo(1);
            assertThat(second.get("warnings").isEmpty()).isTrue();
            assertThat(view(token, first.get("importId").asLong()).get("warnings").isEmpty()).isTrue();
            assertThat(storedWarnings(first.get("importId").asLong())).contains("\"totalCount\": 0");
            assertThat(tx(txId(userId, "가게", "REFUND")).get("exclusion_reason")).isEqualTo("REFUND_MATCHED");
            assertThat(ledgerVersion(userId)).isEqualTo(version + 1);
            assertThat((String) events(userId).getLast().get("payload")).contains("\"category\": \"Restaurants\"")
                    .contains("\"date\": \"2026-11-02\"");
        }

        @Test
        void stillUnmatchedRefundInEarlierImportGetsUpdatedReason() {
            String token = login(EMAIL);
            JsonNode first = processCard(token, card("2026-11-10,카드A,가게,-7000,일반음식점,Y"));
            processCard(token, card("2026-11-02,카드A,가게,9000,일반음식점,N"));
            JsonNode w = view(token, first.get("importId").asLong()).get("warnings");
            assertThat(w).hasSize(1);
            assertThat(w.get(0).get("reason").asString()).isEqualTo("AMOUNT_MISMATCH");
        }

        @Test
        void manualTransactionIsNotARefundCandidate() {
            String token = login(EMAIL);
            Res manual = postJson("/api/v1/me/transactions", json("transactedOn", "2026-11-02", "description", "가게",
                    "amount", 7000, "txType", "EXPENSE", "category", "Restaurants", "accountName", "카드A"),
                    "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString());
            assertThat(manual.status()).isEqualTo(201);
            JsonNode v = processCard(token, card("2026-11-10,카드A,가게,-7000,일반음식점,Y"));
            assertThat(v.get("warnings").get(0).get("reason").asString()).isEqualTo("ORIGINAL_NOT_FOUND");
            long manualId = manual.json().get("transaction").get("id").asLong();
            assertThat(tx(manualId).get("is_excluded")).isEqualTo(false);
        }

        @Test
        void matchedOriginalKeepsAnomalyScoreAndReasonButIsNoLongerAnomaly() {
            String token = login(EMAIL);
            long userId = userId(EMAIL);
            processCard(token, card("2026-11-02,카드A,가게,7000,일반음식점,N"));
            long originalId = txId(userId, "가게", "NORMAL");
            jdbcTemplate.update("UPDATE transactions SET expense_type = 'VARIABLE', is_anomaly = TRUE, anomaly_score = 3.1, "
                    + "anomaly_reason = 'Z_SCORE', anomaly_checked_at = now() WHERE id = ?", originalId);
            processCard(token, card("2026-11-10,카드A,가게,-7000,일반음식점,Y"));
            Map<String, Object> original = tx(originalId);
            assertThat(original.get("is_anomaly")).isEqualTo(false);
            assertThat(original.get("anomaly_reason")).isEqualTo("Z_SCORE");
            assertThat(((java.math.BigDecimal) original.get("anomaly_score"))).isEqualByComparingTo("3.1");
            assertThat(original.get("anomaly_checked_at")).isNotNull();
            assertThat(original.get("expense_type")).isEqualTo("VARIABLE");
            JsonNode listed = get("/api/v1/me/transactions?includeExcluded=true", "Authorization", bearer(token)).json();
            JsonNode o = null;
            for (JsonNode n : listed.get("items")) {
                if (n.get("id").asLong() == originalId) {
                    o = n;
                }
            }
            assertThat(o).isNotNull();
            assertThat(o.get("isAnomaly").asBoolean()).isFalse();
            assertThat(o.get("isExcluded").asBoolean()).isTrue();
            assertThat(o.get("exclusionReason").asString()).isEqualTo("REFUND_MATCHED");
        }
    }

    @Nested
    class Warnings {

        @Test
        void possibleManualDuplicateIsReported() {
            String token = login(EMAIL);
            Res manual = postJson("/api/v1/me/transactions", json("transactedOn", "2026-11-02", "description", "김밥천국",
                    "amount", 8000, "txType", "EXPENSE", "category", "Restaurants", "accountName", "Cash"),
                    "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString());
            JsonNode v = processCard(token, card("2026-11-01,카드A,다른가게,1000,일반음식점,N",
                    "2026-11-02,카드A,김밥천국,8000,일반음식점,N"));
            assertThat(v.get("insertedCount").asInt()).isEqualTo(2);             // 수동·CSV는 서로 중복 판정하지 않는다
            JsonNode w = v.get("warnings").get(0);
            assertThat(w.get("type").asString()).isEqualTo("POSSIBLE_MANUAL_DUPLICATE");
            assertThat(w.get("row").asInt()).isEqualTo(2);
            assertThat(w.get("transactionId").asLong()).isEqualTo(manual.json().get("transaction").get("id").asLong());
        }

        private JsonNode unmatchedRefunds(String token, int n) {
            List<String> rows = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                rows.add("2026-11-10,카드A,가게" + i + ",-1000,일반음식점,Y");
            }
            return processCard(token, card(rows.toArray(String[]::new)));
        }

        @Test
        void allWarningsAreStoredButApiReturnsFirst100WithExactCount() {
            String token = login(EMAIL);
            JsonNode v = unmatchedRefunds(token, 120);
            assertThat(v.get("warnings")).hasSize(100);
            assertThat(v.get("warningCount").asInt()).isEqualTo(120);
            assertThat(storedWarnings(v.get("importId").asLong())).contains("\"totalCount\": 120");
            assertThat(v.get("warnings").get(99).get("row").asInt()).isEqualTo(100);   // 앞의 100건 (행 번호 순)
        }

        @Test
        void warningCountIsZeroWithoutWarnings() {
            String token = login(EMAIL);
            JsonNode v = processCard(token, card("2026-11-01,카드A,가게,1000,주유소,N"));
            assertThat(v.get("warnings").isEmpty()).isTrue();
            assertThat(v.get("warningCount").asInt()).isZero();
            JsonNode failed = processKaggle(token, kaggle());                          // 실패한 import(경고 NULL)도 0
            assertThat(failed.get("warningCount").asInt()).isZero();
        }

        @Test
        void exactly100And101Warnings() {
            String a = login(EMAIL);
            JsonNode hundred = unmatchedRefunds(a, 100);
            assertThat(hundred.get("warnings")).hasSize(100);
            assertThat(hundred.get("warningCount").asInt()).isEqualTo(100);
            String b = login("other-" + EMAIL);
            JsonNode over = unmatchedRefunds(b, 101);
            assertThat(over.get("warnings")).hasSize(100);
            assertThat(over.get("warningCount").asInt()).isEqualTo(101);
        }

        @Test
        void rematchDecreasesWarningCountOfEarlierImportInSameTransaction() {
            String token = login(EMAIL);
            JsonNode first = processCard(token, card("2026-11-10,카드A,가게A,-7000,일반음식점,Y",
                    "2026-11-10,카드A,가게B,-8000,일반음식점,Y"));
            assertThat(first.get("warningCount").asInt()).isEqualTo(2);
            long firstId = first.get("importId").asLong();

            processCard(token, card("2026-11-02,카드A,가게A,7000,일반음식점,N"));   // 가게A만 재매칭
            JsonNode after = view(token, firstId);
            assertThat(after.get("warningCount").asInt()).isEqualTo(1);
            assertThat(after.get("warnings")).hasSize(1);
            assertThat(after.get("warnings").get(0).get("row").asInt()).isEqualTo(2);
            assertThat(storedWarnings(firstId)).contains("\"totalCount\": 1");

            JsonNode history = get("/api/v1/me/imports", "Authorization", bearer(token)).json().get("items");
            for (JsonNode item : history) {
                if (item.get("importId").asLong() == firstId) {
                    assertThat(item.get("warningCount").asInt()).isEqualTo(1);
                    assertThat(item.has("warnings")).isFalse();
                }
            }
        }
    }

    /** CP949 문자셋 (테스트에서 직접 인코딩) */
    static final class CsvCharsets {
        static final java.nio.charset.Charset CP949 = java.nio.charset.Charset.forName("x-windows-949");
    }
}
