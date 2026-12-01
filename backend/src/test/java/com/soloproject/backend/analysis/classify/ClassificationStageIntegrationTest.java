package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

import tools.jackson.databind.JsonNode;

/**
 * CLASSIFY 처리기 전체 흐름 (테스트 전용 DB + WireMock, 가짜 거래). 요청에 들어간 대상·이력을 직접 확인하고, 결과는 DB 상태로 확인한다.
 */
class ClassificationStageIntegrationTest extends ClassifyTestSupport {

    private long create(long userId, String date, String desc, String category, long amount) {
        return transactionService.create(userId, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse(date), desc, amount, "EXPENSE", category, "Cash"))
                .transactionId();
    }

    private void runUntilIdle(OutboxRelay relay) {
        for (int i = 0; i < 20 && relay.runOnce().processed() > 0; i++) {
            // CLASSIFY만 처리기가 있으므로 ANOMALY 이벤트는 PENDING으로 남는다
        }
    }

    private List<Long> targetIds(JsonNode req) {
        return ids(req.get("targets"), "transaction_id");
    }

    private List<Long> historyIds(JsonNode req) {
        return ids(req.get("history"), "transaction_id");
    }

    // ================================================================== 수동 등록

    @Test
    void manualCreateClassifiesItselfAndTheNextTwoMonthsUsingTheirWindowsAsHistory() {
        long u = user("create@example.com");
        long jul = row(u, "2019-07-09", "spotify", "Music", 14378, "VARIABLE");
        long aug = row(u, "2019-08-09", "spotify", "Music", 14378, "VARIABLE");
        long oct = row(u, "2019-10-09", "spotify", "Music", 14378, "VARIABLE");
        long nov = row(u, "2019-11-09", "spotify", "Music", 14378, "VARIABLE");
        long dec = row(u, "2019-12-09", "spotify", "Music", 14378, "VARIABLE");   // m+3: 대상 아님
        long other = row(u, "2019-09-10", "netflix", "Music", 13900, "VARIABLE");
        long ledger0 = ledger(u);
        long sep = create(u, "2019-09-09", "spotify", "Music", 14378);

        relay().runOnce();

        assertThat(CLASSIFIER.requests).hasSize(1);
        JsonNode req = CLASSIFIER.requests.getFirst();
        assertThat(targetIds(req)).containsExactlyInAnyOrder(sep, oct, nov);
        assertThat(historyIds(req)).containsExactlyInAnyOrder(jul, aug).doesNotContain(dec, other);
        assertThat(req.get("ledger_version").longValue()).isEqualTo(ledger0 + 1);
        for (long id : List.of(sep, oct, nov)) {
            assertThat(tx(id)).containsEntry("expense_type", "FIXED").containsEntry("classification_reason",
                    "RECURRING_PATTERN").containsEntry("billing_day", 9);
        }
        assertThat(tx(sep).get("version")).isEqualTo(1L);
        assertThat(tx(dec)).containsEntry("expense_type", "VARIABLE");
        assertThat(ledger(u)).isEqualTo(ledger0 + 2);   // 등록 +1, 분류 변경 +1 (이벤트당 한 번)

        JsonNode next = anomalyPayload();
        assertThat(next.get("trigger").asString()).isEqualTo("CLASSIFIED");
        assertThat(next.get("source_trigger").asString()).isEqualTo("MANUAL_CREATED");
        assertThat(next.get("transaction_ids").toString()).contains(Long.toString(sep), Long.toString(oct),
                Long.toString(nov));
        // VARIABLE → FIXED로 바뀐 거래의 (category, date)가 이상 판정 영향 범위로 넘어간다
        assertThat(next.get("affected").toString()).contains("2019-10-09", "2019-11-09", "2019-09-09");
        assertThat(next.get("classified_ledger_version").longValue()).isEqualTo(ledger0 + 2);
        assertThat(next.get("_relay").get("parent_event_id").asString()).isNotBlank();
    }

    // ================================================================== 수정: 변경 전·후, 연도 경계

    @Test
    void manualUpdateReclassifiesBothTheOldAndTheNewDescriptionAndMonthAcrossTheYearBoundary() throws Exception {
        long u = user("update@example.com");
        long id = create(u, "2019-09-05", "gym a", "Shopping", 50000);
        long oldNeighbor = row(u, "2019-10-05", "gym a", "Shopping", 50000, "VARIABLE");
        long newNeighbor = row(u, "2020-01-05", "gym b", "Shopping", 50000, "VARIABLE");
        long newHistory = row(u, "2019-11-05", "gym b", "Shopping", 50000, "VARIABLE");
        relay().runOnce();
        CLASSIFIER.requests.clear();
        long version = (Long) tx(id).get("version");

        transactionService.update(u, id, version, PatchFields.parse(jsonMapper.readTree(
                "{\"description\":\"gym b\",\"transactedOn\":\"2019-12-05\"}")));
        JsonNode payload = jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE event_type = 'ClassificationRequested'
                 AND payload->>'trigger' = 'MANUAL_UPDATED'""", String.class));
        JsonNode ca = payload.get("classification_affected");   // JSONB는 키 순서를 바꾸므로 값으로 비교한다
        assertThat(ca.size()).isEqualTo(2);
        assertThat(ca.get(0).get("normalized_description").asString()).isEqualTo("gym a");
        assertThat(ca.get(0).get("date").asString()).isEqualTo("2019-09-05");
        assertThat(ca.get(1).get("normalized_description").asString()).isEqualTo("gym b");
        assertThat(ca.get(1).get("date").asString()).isEqualTo("2019-12-05");
        assertThat(payload.get("affected").toString()).contains("2019-09-05", "2019-12-05");

        relay().runOnce();
        List<Long> targets = CLASSIFIER.requests.stream().flatMap(r -> targetIds(r).stream()).toList();
        assertThat(targets).containsExactlyInAnyOrder(id, oldNeighbor, newNeighbor);   // 2020-01은 2019-12의 m+1
        List<Long> history = CLASSIFIER.requests.stream().flatMap(r -> historyIds(r).stream()).toList();
        assertThat(history).contains(newHistory);   // 2019-12 창(10~12월)의 같은 가맹점
    }

    // ================================================================== 삭제 (N1)

    @Test
    void deleteStartsAtClassifyExcludesTheDeletedRowAndReclassifiesNeighbors() {
        long u = user("delete@example.com");
        long jul = row(u, "2019-07-03", "netflix", "Music", 13900, "FIXED");
        long aug = row(u, "2019-08-03", "netflix", "Music", 13900, "FIXED");
        long sep = create(u, "2019-09-03", "netflix", "Music", 13900);
        long oct = row(u, "2019-10-03", "netflix", "Music", 13900, "FIXED");
        relay().runOnce();
        CLASSIFIER.requests.clear();
        assertThat(tx(oct)).containsEntry("expense_type", "FIXED");

        transactionService.delete(u, sep, null);
        relay().runOnce();

        JsonNode req = CLASSIFIER.requests.getFirst();
        assertThat(targetIds(req)).containsExactlyInAnyOrder(oct).doesNotContain(sep);
        assertThat(historyIds(req)).containsExactlyInAnyOrder(aug).doesNotContain(sep, jul);
        assertThat(tx(oct)).containsEntry("expense_type", "VARIABLE");   // 9월 근거가 사라져 반복 결제가 아님
        JsonNode next = anomalyPayload();
        assertThat(next.get("source_trigger").asString()).isEqualTo("MANUAL_DELETED");
        assertThat(next.get("affected").toString()).contains("2019-09-03", "2019-10-03");   // 삭제 전 + 분류 변경
        assertThat(next.get("transaction_ids").toString()).contains(Long.toString(sep), Long.toString(oct));
    }

    // ================================================================== 사용자 확정

    @Test
    void userOverriddenRowsAreNeverTargetsButAreUsedAsHistory() {
        long u = user("override@example.com");
        long jul = row(u, "2019-07-09", "spotify", "Music", 14378, "VARIABLE", true, null);
        long aug = row(u, "2019-08-09", "spotify", "Music", 14378, "FIXED", true, null);
        long sepOverridden = row(u, "2019-09-20", "spotify", "Music", 14378, "VARIABLE", true, null);
        long sep = create(u, "2019-09-09", "spotify", "Music", 14378);
        relay().runOnce();
        JsonNode req = CLASSIFIER.requests.getFirst();
        assertThat(targetIds(req)).containsExactly(sep);
        assertThat(historyIds(req)).contains(jul, aug, sepOverridden);
        assertThat(tx(sepOverridden)).containsEntry("expense_type", "VARIABLE").containsEntry("is_user_overridden", true);
        assertThat(tx(aug)).containsEntry("expense_type", "FIXED");
        assertThat(tx(sep)).containsEntry("expense_type", "VARIABLE");   // 같은 달 2건 → 반복 결제 아님
    }

    // ================================================================== CSV

    @Test
    void csvImportTargetsOnlyRowsInsertedByThatImportPlusNeighbors() {
        long u = user("csv@example.com");
        long imp = importBatch(u);
        long a1 = row(u, "2019-05-01", "power co", "Utilities", 30000, "UNCLASSIFIED", false, imp);
        long a2 = row(u, "2019-05-02", "cafe", "Coffee Shops", 4500, "UNCLASSIFIED", false, imp);
        long existingSameImportMonth = row(u, "2019-06-01", "cafe", "Coffee Shops", 4500, "VARIABLE");
        long farAway = row(u, "2019-09-01", "cafe", "Coffee Shops", 4500, "VARIABLE");
        long older = row(u, "2019-03-01", "cafe", "Coffee Shops", 4500, "VARIABLE");
        long eventId = event(u, Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "inserted_count", 2,
                "coverage_expanded", true, "period_start", "2019-05-01", "period_end", "2019-05-31",
                "transaction_ids", List.of(), "affected", List.of()));

        relay().runOnce();

        List<Long> targets = CLASSIFIER.requests.stream().flatMap(r -> targetIds(r).stream()).toList();
        assertThat(targets).containsExactlyInAnyOrder(a1, a2, existingSameImportMonth);
        assertThat(targets).doesNotContain(farAway, older);
        assertThat(tx(a1)).containsEntry("expense_type", "FIXED").containsEntry("classification_reason", "CATEGORY_RULE");
        assertThat(tx(a2)).containsEntry("expense_type", "VARIABLE");
        assertThat(status(eventId)).isEqualTo("PUBLISHED");
        JsonNode next = anomalyPayload();
        assertThat(next.get("import_id").longValue()).isEqualTo(imp);
        assertThat(next.get("coverage_expanded").booleanValue()).isTrue();
        assertThat(next.get("period_start").asString()).isEqualTo("2019-05-01");
        assertThat(next.get("inserted_count").longValue()).isEqualTo(2);
        assertThat(next.get("transaction_ids").toString()).doesNotContain(Long.toString(a1), Long.toString(a2));
        assertThat(next.get("affected").toString()).contains("2019-05-02");   // 새 변동비 행
    }

    @Test
    void coverageOnlyImportSendsNoHttpButStillRecordsTheNextStageWithPeriodInfo() {
        long u = user("coverage@example.com");
        long imp = importBatch(u);
        long ledger0 = ledger(u);
        long eventId = event(u, Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "inserted_count", 0,
                "coverage_expanded", true, "period_start", "2019-12-01", "period_end", "2019-12-31",
                "transaction_ids", List.of(), "affected", List.of()));
        relay().runOnce();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(status(eventId)).isEqualTo("PUBLISHED");
        assertThat(ledger(u)).isEqualTo(ledger0);
        JsonNode next = anomalyPayload();
        assertThat(next.get("period_end").asString()).isEqualTo("2019-12-31");
        assertThat(next.get("coverage_expanded").booleanValue()).isTrue();
    }

    @Test
    void refundAffectedIsPassedThroughWithoutReclassifyingTheOriginal() {
        long u = user("refund@example.com");
        long imp = importBatch(u);
        long original = row(u, "2019-05-03", "shop", "Shopping", 10000, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                original);
        event(u, Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "inserted_count", 0, "coverage_expanded", false,
                "transaction_ids", List.of(original), "affected", List.of(Map.of("category", "Shopping",
                        "date", "2019-05-03"))));
        relay().runOnce();
        assertThat(server.getAllServeEvents()).isEmpty();
        JsonNode next = anomalyPayload();
        assertThat(next.get("transaction_ids").toString()).contains(Long.toString(original));
        assertThat(next.get("affected").toString()).contains("Shopping", "2019-05-03");
    }

    // ================================================================== 버전 정책

    @Test
    void sameResultKeepsAllVersionsButStillRecordsTheNextStage() {
        long u = user("same@example.com");
        long a = row(u, "2019-05-05", "cafe", "Coffee Shops", 4500, "VARIABLE");
        long ledger0 = ledger(u);
        long eventId = event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a), "affected",
                List.of(), "classification_affected", List.of(Map.of("normalized_description", "cafe",
                        "date", "2019-05-05"))));
        relay().runOnce();
        assertThat(tx(a)).containsEntry("version", 0L).containsEntry("expense_type", "VARIABLE");
        assertThat(ledger(u)).isEqualTo(ledger0);
        assertThat(status(eventId)).isEqualTo("PUBLISHED");
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'"))
                .isEqualTo(1);
    }

    @Test
    void variableToFixedClearsAnomalyAndReasonOrBillingDayOnlyChangesBumpTheVersion() {
        long u = user("change@example.com");
        long anomaly = row(u, "2019-05-05", "power co", "Utilities", 30000, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_anomaly = TRUE, anomaly_reason = 'Z_SCORE', anomaly_score = 3.5 "
                + "WHERE id = ?", anomaly);
        long reasonOnly = row(u, "2019-05-07", "internet co", "Internet", 30000, "FIXED");   // reason DEFAULT → CATEGORY_RULE
        long billingOnly = row(u, "2019-05-08", "phone co", "Mobile Phone", 30000, "FIXED");
        jdbcTemplate.update("UPDATE transactions SET classification_reason = 'CATEGORY_RULE', billing_day = 20 WHERE id = ?",
                billingOnly);
        long ledger0 = ledger(u);
        event(u, Map.of("trigger", "MANUAL_UPDATED", "transaction_ids", List.of(anomaly, reasonOnly, billingOnly),
                "affected", List.of(), "classification_affected", List.of()));
        relay().runOnce();

        assertThat(tx(anomaly)).containsEntry("expense_type", "FIXED").containsEntry("is_anomaly", false)
                .containsEntry("version", 1L);
        assertThat(tx(anomaly).get("anomaly_reason")).isNull();
        assertThat(tx(anomaly).get("anomaly_score")).isNull();
        assertThat(tx(reasonOnly)).containsEntry("classification_reason", "CATEGORY_RULE").containsEntry("version", 1L);
        assertThat(tx(billingOnly)).containsEntry("billing_day", 8).containsEntry("version", 1L);
        assertThat(ledger(u)).isEqualTo(ledger0 + 1);   // 바뀐 행이 3개여도 한 번
        assertThat(anomalyPayload().get("affected").toString()).contains("2019-05-05");   // VARIABLE에서 빠짐
    }

    // ================================================================== 레거시·손상 페이로드

    @Test
    void legacyManualEventsReclassifyAllEligibleRowsFromTheAffectedMonthForThreeMonths() {
        long u = user("legacy@example.com");
        long id = row(u, "2019-05-10", "renamed", "Shopping", 1000, "VARIABLE");
        long sameMonthOther = row(u, "2019-05-20", "something", "Groceries", 2000, "VARIABLE");
        long twoLater = row(u, "2019-07-31", "else", "Groceries", 3000, "VARIABLE");
        long threeLater = row(u, "2019-08-01", "else", "Groceries", 3000, "VARIABLE");
        long before = row(u, "2019-04-30", "else", "Groceries", 3000, "VARIABLE");
        event(u, Map.of("trigger", "MANUAL_UPDATED", "transaction_ids", List.of(id),
                "affected", List.of(Map.of("category", "Shopping", "date", "2019-05-01"))));   // P2 형식 (새 키 없음)
        relay().runOnce();
        List<Long> targets = CLASSIFIER.requests.stream().flatMap(r -> targetIds(r).stream()).toList();
        assertThat(targets).contains(id, sameMonthOther, twoLater).doesNotContain(threeLater, before);
    }

    @Test
    void corruptPayloadsFailWithoutHttpAndAreNotPublished() {
        long u = user("corrupt@example.com");
        long a = event(u, Map.of("trigger", "SOMETHING"));
        long b = event(u, Map.of("trigger", "MANUAL_DELETED", "transaction_ids", List.of(1), "affected", List.of()));
        long c = event(u, Map.of("trigger", "CSV_IMPORTED", "affected", List.of()));
        for (int i = 0; i < 3; i++) {
            relay().runOnce();
        }
        for (long id : List.of(a, b, c)) {
            // P5 K3: 손상된 페이로드는 다시 해도 같으므로 즉시 DEAD (retry_count +1, 재시도 없음)
            assertThat(status(id)).isEqualTo("DEAD");
            assertThat(lastError(id)).startsWith("PAYLOAD_INVALID:CLASSIFY ");
            assertThat(retryCount(id)).isEqualTo(1);
        }
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    // ================================================================== 분할·장애

    @Test
    void splitRequestsCoverEveryTargetOnceAndAFailedChunkSavesNothing() {
        long u = user("split@example.com");
        long imp = importBatch(u);
        for (int m = 1; m <= 6; m++) {
            row(u, String.format("2019-%02d-09", m), "spotify", "Music", 14378, "UNCLASSIFIED", false, imp);
            row(u, String.format("2019-%02d-15", m), "cafe" + m, "Coffee Shops", 4000, "UNCLASSIFIED", false, imp);
        }
        long eventId = event(u, Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "transaction_ids", List.of(),
                "affected", List.of()));
        CLASSIFIER.failWith500OnCall = 3;   // 세 번째 요청이 500 (재시도도 500이 아니라 성공하지 않게 4번째도 실패)
        CLASSIFIER.beforeRespond = n -> {
            if (n == 4) {
                CLASSIFIER.failWith500OnCall = 4;
            }
        };
        relay(handler(2, 6)).runOnce();
        assertThat(count("SELECT count(*)::int FROM transactions WHERE expense_type = 'UNCLASSIFIED'")).isEqualTo(12);
        assertThat(status(eventId)).isEqualTo("PENDING");
        assertThat(lastError(eventId)).isEqualTo("SERVER_ERROR:500");

        CLASSIFIER.reset();
        clock.set(T0.plusSeconds(10));
        relay(handler(2, 6)).runOnce();
        assertThat(CLASSIFIER.requests.size()).isGreaterThan(1);
        List<Long> all = CLASSIFIER.requests.stream().flatMap(r -> targetIds(r).stream()).toList();
        assertThat(all).hasSize(12).doesNotHaveDuplicates();
        // 반복 결제 판정에 필요한 직전 2개월이 분할돼도 이력으로 들어가 결과가 같다(3월~6월 spotify FIXED)
        assertThat(count("SELECT count(*)::int FROM transactions WHERE normalized_description = 'spotify' "
                + "AND expense_type = 'FIXED'")).isEqualTo(4);
        assertThat(count("SELECT count(*)::int FROM transactions WHERE expense_type = 'UNCLASSIFIED'")).isZero();
        assertThat(status(eventId)).isEqualTo("PUBLISHED");
    }

    @Test
    void circuitOpenReleasesWithoutCountingAndContractViolationIsDead() {
        long u = user("cb@example.com");
        long a = row(u, "2019-05-05", "cafe", "Coffee Shops", 4500, "UNCLASSIFIED");
        long e1 = event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a), "affected", List.of(),
                "classification_affected", List.of()));
        client.circuitBreaker().transitionToOpenState();
        relay().runOnce();
        assertThat(status(e1)).isEqualTo("PENDING");
        assertThat(retryCount(e1)).isZero();
        assertThat(lastError(e1)).isEqualTo("CIRCUIT_OPEN");

        client.circuitBreaker().reset();
        clock.set(T0.plusSeconds(60));
        CLASSIFIER.mutate = r -> {
            r.put("ledger_version", 999_999);   // 응답 계약 위반
            return r;
        };
        relay().runOnce();
        assertThat(status(e1)).isEqualTo("DEAD");
        assertThat(lastError(e1)).startsWith("CONTRACT_VIOLATION:");
        assertThat(tx(a)).containsEntry("expense_type", "UNCLASSIFIED");
    }

    @Test
    void windowLargerThanThePoolLimitIsAnExplicitFailureNotATruncation() {
        long u = user("big@example.com");
        long imp = importBatch(u);
        for (int d = 1; d <= 5; d++) {
            row(u, String.format("2019-05-%02d", d), "cafe", "Coffee Shops", 4000, "UNCLASSIFIED", false, imp);
        }
        long eventId = event(u, Map.of("trigger", "CSV_IMPORTED", "import_id", imp, "transaction_ids", List.of(),
                "affected", List.of()));
        relay(handler(2, 3)).runOnce();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(lastError(eventId)).isEqualTo("INPUT_TOO_LARGE:CLASSIFY_WINDOW");   // P5 K3
        assertThat(status(eventId)).isEqualTo("DEAD");
        assertThat(retryCount(eventId)).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM transactions WHERE expense_type = 'UNCLASSIFIED'")).isEqualTo(5);
    }

    // ================================================================== 버전 충돌·재예약·메타데이터

    @Test
    void ledgerChangeDuringTheCallDiscardsEverythingAndReschedulesWithMetadata() {
        long u = user("race@example.com");
        long a = row(u, "2019-05-05", "power co", "Utilities", 30000, "UNCLASSIFIED");
        UUID root = UUID.randomUUID();
        long eventId = event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a), "affected",
                List.of(), "classification_affected", List.of(), "_relay", Map.of("recovery", Map.of(
                        "root_dead_event_id", root.toString(), "recovery_of", root.toString(), "attempt", 1))));
        CLASSIFIER.beforeRespond = n -> {
            if (n == 1) {
                jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
            }
        };
        OutboxRelay relay = relay();
        relay.runOnce();   // 원래 이벤트 → 재예약 → 같은 polling에서 새 이벤트가 성공

        assertThat(status(eventId)).isEqualTo("PUBLISHED");
        JsonNode resched = jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE event_type = 'ClassificationRequested' AND id <> ?""",
                String.class, eventId));
        assertThat(resched.get("_relay").get("reschedule_count").intValue()).isEqualTo(1);
        assertThat(resched.get("_relay").get("recovery").get("root_dead_event_id").asString()).isEqualTo(root.toString());
        assertThat(CLASSIFIER.calls.get()).isEqualTo(2);
        assertThat(tx(a)).containsEntry("expense_type", "FIXED").containsEntry("version", 1L);   // 새 이벤트의 결과만
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'"))
                .isEqualTo(1);
        assertThat(anomalyPayload().get("_relay").get("recovery").get("attempt").intValue()).isEqualTo(1);
    }

    @Test
    void transactionVersionChangeWithoutLedgerChangeAlsoReschedules() {
        long u = user("txver@example.com");
        long a = row(u, "2019-05-05", "power co", "Utilities", 30000, "UNCLASSIFIED");
        long b = row(u, "2019-05-06", "power co", "Utilities", 30000, "UNCLASSIFIED");
        long eventId = event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a, b), "affected",
                List.of(), "classification_affected", List.of()));
        CLASSIFIER.beforeRespond = n -> {
            if (n == 1) {
                jdbcTemplate.update("UPDATE transactions SET version = version + 1 WHERE id = ?", b);
            }
        };
        relay().runOnce();
        assertThat(status(eventId)).isEqualTo("PUBLISHED");
        assertThat(CLASSIFIER.calls.get()).isEqualTo(2);
        assertThat(tx(a)).containsEntry("version", 1L);   // 첫 결과는 버려지고 재예약 결과만 저장
        assertThat(tx(b)).containsEntry("version", 2L);
    }

    @Test
    void lateWorkerResultIsRejectedAndOnlyOneNextEventExists() {
        long u = user("late@example.com");
        long a = row(u, "2019-05-05", "power co", "Utilities", 30000, "UNCLASSIFIED");
        event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a), "affected", List.of(),
                "classification_affected", List.of()));
        OutboxRelay other = relay();
        CLASSIFIER.beforeRespond = n -> {
            if (n == 1) {
                clock.set(T0.plusSeconds(130));   // 첫 작업자 선점 만료
                CLASSIFIER.beforeRespond = m -> { };
                other.runOnce();                 // 다른 작업자가 다시 선점해 끝냄
            }
        };
        OutboxRelay.TickResult r = relay().runOnce();
        assertThat(r.results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(tx(a)).containsEntry("version", 1L);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'"))
                .isEqualTo(1);
    }

    @Test
    void anomalyScoreDecimalIsUntouchedForVariableResults() {
        long u = user("keep@example.com");
        long a = row(u, "2019-05-05", "cafe", "Coffee Shops", 4500, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET anomaly_score = -0.532 WHERE id = ?", a);
        event(u, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(a), "affected", List.of(),
                "classification_affected", List.of()));
        relay().runOnce();
        assertThat((BigDecimal) tx(a).get("anomaly_score")).isEqualByComparingTo("-0.532");
        assertThat(tx(a)).containsEntry("version", 0L);
    }
}
