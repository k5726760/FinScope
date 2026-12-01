package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.transaction.PatchFields;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;

import tools.jackson.databind.JsonNode;

/**
 * TransactionService가 기록하는 ClassificationRequested 페이로드 (P5 D9): 변경 전·후 분류 적격 여부에 따른
 * {@code classification_affected}, 기존 {@code affected} 보존, 삭제 이벤트 종류.
 */
class ClassificationAffectedPayloadIntegrationTest extends ClassifyTestSupport {

    private long create(long u, String date, String desc, String txType, String category) {
        return transactionService.create(u, UUID.randomUUID().toString(),
                new CreateTransactionRequest(LocalDate.parse(date), desc, 1000L, txType, category, null)).transactionId();
    }

    private JsonNode last(String trigger) {
        return jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE payload->>'trigger' = ? ORDER BY id DESC LIMIT 1""",
                String.class, trigger));
    }

    private void patch(long u, long id, String json) throws Exception {
        long v = (Long) tx(id).get("version");
        transactionService.update(u, id, v, PatchFields.parse(jsonMapper.readTree(json)));
    }

    @Test
    void createRecordsTheKeyOnlyForEligibleExpenses() {
        long u = user("p1@example.com");
        create(u, "2019-09-01", "Cafe  Latte!", "EXPENSE", "Coffee Shops");
        JsonNode p = last("MANUAL_CREATED");
        assertThat(p.get("classification_affected").get(0).get("normalized_description").asString()).isEqualTo("cafe latte");
        assertThat(p.get("affected").size()).isEqualTo(1);

        create(u, "2019-09-02", "salary", "INCOME", "Paycheck");
        assertThat(last("MANUAL_CREATED").get("classification_affected").size()).isZero();
        create(u, "2019-09-03", "card", "EXPENSE", "Credit Card Payment");
        assertThat(last("MANUAL_CREATED").get("classification_affected").size()).isZero();
    }

    @Test
    void updateRecordsBeforeAndAfterEligibilitySeparately() throws Exception {
        long u = user("p2@example.com");
        long id = create(u, "2019-09-01", "cafe", "EXPENSE", "Coffee Shops");

        patch(u, id, "{\"txType\":\"INCOME\",\"category\":\"Paycheck\"}");            // 지출 → 수입: 변경 전만
        JsonNode toIncome = last("MANUAL_UPDATED");
        assertThat(toIncome.get("classification_affected").size()).isEqualTo(1);
        assertThat(toIncome.get("classification_affected").get(0).get("normalized_description").asString()).isEqualTo("cafe");

        patch(u, id, "{\"txType\":\"EXPENSE\",\"category\":\"Coffee Shops\",\"description\":\"bakery\"}");   // 수입 → 지출: 변경 후만
        JsonNode toExpense = last("MANUAL_UPDATED");
        assertThat(toExpense.get("classification_affected").size()).isEqualTo(1);
        assertThat(toExpense.get("classification_affected").get(0).get("normalized_description").asString()).isEqualTo("bakery");

        patch(u, id, "{\"description\":\"BAKERY!\"}");   // 정규화 값이 같음: 키 하나(중복 제거), 이벤트는 기록
        JsonNode sameKey = last("MANUAL_UPDATED");
        assertThat(sameKey.get("classification_affected").size()).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE payload->>'trigger' = 'MANUAL_UPDATED'")).isEqualTo(3);
    }

    @Test
    void deleteIsClassificationRequestedWithTheKeyBeforeDeletionAndKeepsAffected() {
        long u = user("p3@example.com");
        long id = create(u, "2019-09-01", "netflix", "EXPENSE", "Music");
        long card = create(u, "2019-09-02", "card", "EXPENSE", "Credit Card Payment");
        long ledger0 = ledger(u);

        transactionService.delete(u, id, null);
        JsonNode p = last("MANUAL_DELETED");
        assertThat(jdbcTemplate.queryForObject("SELECT event_type FROM outbox_events WHERE payload->>'trigger' = 'MANUAL_DELETED'",
                String.class)).isEqualTo("ClassificationRequested");
        assertThat(p.get("classification_affected").get(0).get("normalized_description").asString()).isEqualTo("netflix");
        assertThat(p.get("classification_affected").get(0).get("date").asString()).isEqualTo("2019-09-01");
        assertThat(p.get("affected").get(0).get("category").asString()).isEqualTo("Music");
        assertThat(ledger(u)).isEqualTo(ledger0 + 1);

        transactionService.delete(u, card, null);
        assertThat(last("MANUAL_DELETED").get("classification_affected").size()).isZero();   // 카드대금은 분류 대상 아님
        transactionService.delete(u, id, null);   // 재삭제: 변화 없음
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE payload->>'trigger' = 'MANUAL_DELETED'")).isEqualTo(2);
    }

    @Test
    void userOverrideStaysAnomalyCheckRequested() {
        long u = user("p4@example.com");
        long id = create(u, "2019-09-01", "gym", "EXPENSE", "Shopping");
        long v = (Long) tx(id).get("version");
        transactionService.confirmExpenseType(u, id, v, "FIXED", false);
        assertThat(jdbcTemplate.queryForObject("SELECT event_type FROM outbox_events WHERE payload->>'trigger' = 'USER_OVERRIDE'",
                String.class)).isEqualTo("AnomalyCheckRequested");
    }
}
