package com.soloproject.backend.transaction;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.transaction.dto.TransactionView;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * V3 정밀도(anomaly_score NUMERIC(18,3))로 저장된 큰 점수가 JPA → {@link TransactionView} → JSON을 거쳐도
 * 기존 계약대로 지수 표기 없는 10진수 문자열(소수 셋째 자리)로 나가는지 확인한다 (API §1.2, P5 5-1).
 * 업무 코드는 바꾸지 않았다. 가짜 거래만 쓴다.
 */
class TransactionViewPrecisionIntegrationTest extends PostgresIntegrationTest {

    @Autowired
    private LedgerTransactionRepository transactions;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void largeScoresAreSerializedAsPlainDecimalStrings() {
        long userId = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('view@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        String[] scores = {"3118321.684", "72104091423297.222", "-72104091423297.222", "999999999999999.999",
                "100000000000000.000", "12.300"};
        for (int i = 0; i < scores.length; i++) {
            long id = jdbcTemplate.queryForObject("""
                    INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description,
                        amount_krw, tx_type, category, expense_type, anomaly_score, row_fingerprint)
                    VALUES (?, 'CSV', DATE '2019-09-22', 'Shop', 'shop', 1000, 'EXPENSE', 'Shopping', 'VARIABLE', ?, ?)
                    RETURNING id
                    """, Long.class, userId, new BigDecimal(scores[i]), Integer.toString(i).repeat(64));

            LedgerTransaction entity = transactions.findActive(id, userId).orElseThrow();
            assertThat(entity.getAnomalyScore()).isEqualTo(new BigDecimal(scores[i]));

            TransactionView view = TransactionView.from(entity);
            assertThat(view.anomalyScore()).isEqualTo(scores[i]);

            JsonNode json = jsonMapper.readTree(jsonMapper.writeValueAsString(view));
            assertThat(json.get("anomalyScore").isString()).isTrue();
            assertThat(json.get("anomalyScore").asString()).isEqualTo(scores[i]).doesNotContain("E", "e");
        }
    }
}
