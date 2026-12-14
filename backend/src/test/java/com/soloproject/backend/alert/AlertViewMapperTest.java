package com.soloproject.backend.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.alert.dto.AlertPayloadView;
import com.soloproject.backend.alert.dto.AlertView;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** P6-5 저장 payload → 공개 DTO 변환 (API §6). Spring 없이 실행한다 */
class AlertViewMapperTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant CREATED = Instant.parse("2026-11-24T06:31:05.123456Z");
    private final AlertViewMapper mapper = new AlertViewMapper(JSON);

    private static AlertRepository.AlertRow anomaly(String payload, Long txId, boolean found, boolean deleted) {
        return anomaly(payload, txId, found, deleted, false);
    }

    private static AlertRepository.AlertRow anomaly(String payload, Long txId, boolean found, boolean deleted,
                                                    boolean refunded) {
        return new AlertRepository.AlertRow(31, "ANOMALY_DETECTED", LocalDate.parse("2019-09-22"),
                "이상 지출이 감지되었습니다: Restaurants 176,330원", txId, payload, false, CREATED, found, deleted, refunded);
    }

    private static AlertRepository.AlertRow budget(String payload, Long txId) {
        return new AlertRepository.AlertRow(30, "DAILY_BUDGET_EXCEEDED", LocalDate.parse("2019-09-30"),
                "일일 예산을 초과했습니다: 2019-09-30 지출 152,000원, 예산 120,000원", txId, payload, true, CREATED, false,
                false, false);
    }

    private static final String WRITER_ANOMALY = """
            {"transaction_id":797,"transacted_on":"2019-09-22","category":"Restaurants","amount_krw":176330,"anomaly_score":"5.746"}""";
    private static final String WRITER_BUDGET = "{\"spent\":152000,\"budget\":120000,\"over\":32000}";

    @Test
    void anomalyPayloadIsRenamedAndInternalKeysAreDropped() {
        AlertView v = mapper.toView(anomaly(WRITER_ANOMALY, 797L, true, false));
        assertThat(v.payload()).isEqualTo(new AlertPayloadView.Anomaly(176_330, "5.746", "Restaurants"));
        assertThat(v.transactionId()).isEqualTo(797L);
        assertThat(v.transactionState()).isEqualTo("ACTIVE");
        assertThat(v.transactionDeleted()).isFalse();
        assertThat(v.isRead()).isFalse();
        assertThat(v.createdAt().toString()).isEqualTo("2026-11-24T15:31:05+09:00");

        JsonNode json = JSON.readTree(JSON.writeValueAsString(v));
        assertThat(json.propertyNames()).containsExactly("id", "alertType", "alertDate", "message", "transactionId",
                "payload", "transactionDeleted", "transactionState", "isRead", "createdAt");
        // WU-D 승인 계약 변경: 저장 category 공개. 내부 키 이름은 여전히 나가지 않는다
        assertThat(json.get("payload").propertyNames()).containsExactly("amount", "anomalyScore", "category");
        assertThat(json.toString()).doesNotContain("amount_krw", "anomaly_score", "transacted_on", "transaction_id");
    }

    @Test
    void anomalyScoreNullIsNormalAndStaysAsJsonNull() {
        AlertView v = mapper.toView(anomaly(
                "{\"amount_krw\":176330,\"anomaly_score\":null}", 797L, true, false));
        assertThat(((AlertPayloadView.Anomaly) v.payload()).anomalyScore()).isNull();
        JsonNode p = JSON.readTree(JSON.writeValueAsString(v)).get("payload");
        assertThat(p.has("anomalyScore")).isTrue();
        assertThat(p.get("anomalyScore").isNull()).isTrue();
    }

    @Test
    void decimalScoreStringIsKeptWithoutRounding() {
        AlertView v = mapper.toView(anomaly("{\"amount_krw\":1,\"anomaly_score\":\"12345.100\"}", 1L, true, false));
        assertThat(((AlertPayloadView.Anomaly) v.payload()).anomalyScore()).isEqualTo("12345.100");
    }

    @Test
    void zeroAmountsArePreservedNotTreatedAsMissing() {
        assertThat(mapper.toView(anomaly("{\"amount_krw\":0,\"anomaly_score\":\"0\"}", 1L, true, false)).payload())
                .isEqualTo(new AlertPayloadView.Anomaly(0, "0", null));
        assertThat(mapper.toView(budget("{\"spent\":0,\"budget\":0,\"over\":0}", null)).payload())
                .isEqualTo(new AlertPayloadView.DailyBudget(0, 0, 0));
    }

    @Test
    void budgetPayloadKeepsNamesAndTransactionDeletedIsNull() {
        AlertView v = mapper.toView(budget(WRITER_BUDGET, null));
        assertThat(v.payload()).isEqualTo(new AlertPayloadView.DailyBudget(152_000, 120_000, 32_000));
        assertThat(v.transactionId()).isNull();
        assertThat(v.transactionDeleted()).isNull();
        assertThat(v.transactionState()).isNull();
        assertThat(v.isRead()).isTrue();
        JsonNode json = JSON.readTree(JSON.writeValueAsString(v));
        assertThat(json.get("payload").propertyNames()).containsExactly("spent", "budget", "over", "budgetBasis");   // X12
        assertThat(json.get("payload").get("budgetBasis").asString()).isEqualTo("CONFIRMED");   // 근거 키가 없는 저장 알림
        assertThat(json.get("transactionDeleted").isNull()).isTrue();
        assertThat(json.has("transactionState")).isTrue();
        assertThat(json.get("transactionState").isNull()).isTrue();
        assertThat(json.get("transactionId").isNull()).isTrue();
    }

    @Test
    void softDeletedLinkedTransactionIsTrue() {
        assertThat(mapper.toView(anomaly(WRITER_ANOMALY, 797L, true, true)).transactionDeleted()).isTrue();
    }

    @Test
    void unknownStoredKeysAndDescriptionAreNeverCopied() {
        AlertView v = mapper.toView(anomaly(
                "{\"amount_krw\":5,\"anomaly_score\":null,\"description\":\"SECRET-DESC\"}", 1L, true, false));
        assertThat(JSON.writeValueAsString(v)).doesNotContain("SECRET-DESC", "description");
    }

    @Test
    void missingRequiredKeysAreDataErrorsWithKeyNameOnly() {
        assertError(anomaly("{\"anomaly_score\":\"1.0\"}", 1L, true, false), "amount_krw");
        assertError(anomaly("{\"amount_krw\":987654}", 1L, true, false), "anomaly_score");
        assertError(budget("{\"spent\":152000,\"budget\":120000}", null), "over");
        assertError(budget("{\"budget\":120000,\"over\":1}", null), "spent");
        assertError(budget("{\"spent\":1,\"over\":1}", null), "budget");
        assertError(budget(null, null), "payload");
        assertError(anomaly("null", 1L, true, false), "payload");
        assertError(anomaly("[1,2]", 1L, true, false), "payload");
        assertError(budget("\"text\"", null), "payload");
    }

    @Test
    void wrongTypesAreDataErrorsNotConverted() {
        assertError(anomaly("{\"amount_krw\":\"987654\",\"anomaly_score\":null}", 1L, true, false), "amount_krw");
        assertError(anomaly("{\"amount_krw\":987654.5,\"anomaly_score\":null}", 1L, true, false), "amount_krw");
        assertError(anomaly("{\"amount_krw\":null,\"anomaly_score\":null}", 1L, true, false), "amount_krw");
        assertError(anomaly("{\"amount_krw\":99999999999999999999,\"anomaly_score\":null}", 1L, true, false),
                "amount_krw");
        assertError(anomaly("{\"amount_krw\":1,\"anomaly_score\":5.746}", 1L, true, false), "anomaly_score");
        assertError(anomaly("{\"amount_krw\":1,\"anomaly_score\":\"abc\"}", 1L, true, false), "anomaly_score");
        assertError(anomaly("{\"amount_krw\":1,\"anomaly_score\":\"1e3\"}", 1L, true, false), "anomaly_score");
        assertError(budget("{\"spent\":true,\"budget\":1,\"over\":1}", null), "spent");
        assertError(budget("{\"spent\":1,\"budget\":1.0,\"over\":1}", null), "budget");
    }

    @Test
    void transactionLinkMismatchIsDataErrorNotNull() {
        assertError(anomaly(WRITER_ANOMALY, null, false, false), "transaction_id");   // 이상 지출인데 거래 없음
        assertError(anomaly(WRITER_ANOMALY, 797L, false, false), "transaction_id");   // 같은 사용자 거래로 JOIN 안 됨
        assertError(budget(WRITER_BUDGET, 5L), "transaction_id");                      // 예산 알림인데 거래 연결
        assertError(new AlertRepository.AlertRow(1, "OTHER", LocalDate.EPOCH, "m", null, WRITER_BUDGET, false,
                CREATED, false, false, false), "alert_type");
    }

    // ---- 2026-12-03 P6-7d 개선 WU-D ----

    @Test
    void storedCategoryIsPublishedAsIsAndAbsentOrNullBecomesNull() {
        assertThat(category("{\"amount_krw\":1,\"anomaly_score\":null,\"category\":\"Restaurants\"}")).isEqualTo("Restaurants");
        assertThat(category("{\"amount_krw\":1,\"anomaly_score\":null}")).isNull();                        // 키 없음
        assertThat(category("{\"amount_krw\":1,\"anomaly_score\":null,\"category\":null}")).isNull();    // JSON null
        // 알 수 없는 코드도 바꾸거나 거르지 않는다(표시 이름 대응은 클라이언트, 모르는 코드는 일반 문구)
        assertThat(category("{\"amount_krw\":1,\"anomaly_score\":null,\"category\":\"Some New Code\"}"))
                .isEqualTo("Some New Code");
        JsonNode p = JSON.readTree(JSON.writeValueAsString(mapper.toView(anomaly(
                "{\"amount_krw\":1,\"anomaly_score\":null}", 1L, true, false)))).get("payload");
        assertThat(p.has("category")).isTrue();
        assertThat(p.get("category").isNull()).isTrue();
    }

    @Test
    void storedCategoryIsNotReplacedByTheCurrentTransactionAndStoredDataIsUntouched() {
        // 매퍼 입력에는 현재 거래의 카테고리가 없다(JOIN 열 없음). 저장 message·payload 문자열은 그대로 응답 message로 간다
        AlertRepository.AlertRow row = anomaly(WRITER_ANOMALY, 797L, true, false);
        AlertView v = mapper.toView(row);
        assertThat(((AlertPayloadView.Anomaly) v.payload()).category()).isEqualTo("Restaurants");
        assertThat(v.message()).isEqualTo(row.message());
        assertThat(row.payloadJson()).isEqualTo(WRITER_ANOMALY);
        assertThat(java.util.Arrays.stream(AlertRepository.AlertRow.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .doesNotContain("linkedTransactionCategory", "linkedTransactionIsAnomaly");
    }

    @Test
    void nonStringCategoryIsAStoredDataErrorLikeOtherTypeMismatches() {
        assertError(anomaly("{\"amount_krw\":1,\"anomaly_score\":null,\"category\":5}", 1L, true, false), "category");
        assertError(anomaly("{\"amount_krw\":1,\"anomaly_score\":null,\"category\":{}}", 1L, true, false), "category");
    }

    @Test
    void transactionStateFollowsDeletedThenRefundedThenActive() {
        assertThat(state(false, false)).isEqualTo("ACTIVE");
        assertThat(state(false, true)).isEqualTo("REFUNDED");
        assertThat(state(true, false)).isEqualTo("DELETED");
        assertThat(state(true, true)).isEqualTo("DELETED");   // 우선순위 DELETED > REFUNDED
    }

    @Test
    void transactionDeletedIsKeptAndConsistentWithTransactionState() {
        for (boolean deleted : new boolean[] {false, true}) {
            for (boolean refunded : new boolean[] {false, true}) {
                AlertView v = mapper.toView(anomaly(WRITER_ANOMALY, 797L, true, deleted, refunded));
                assertThat(v.transactionDeleted()).isEqualTo(deleted);
                assertThat("DELETED".equals(v.transactionState())).isEqualTo(deleted);
            }
        }
    }

    @Test
    void missingLinkedTransactionStaysAnInternalDataErrorEvenIfFlagsAreSet() {
        // 연결 ID가 있는데 같은 사용자 범위에서 거래를 못 찾으면 상태를 추측하지 않고 기존 500 경로
        assertError(anomaly(WRITER_ANOMALY, 797L, false, false, true), "transaction_id");
        assertError(anomaly(WRITER_ANOMALY, null, false, false, false), "transaction_id");
    }

    private String category(String payload) {
        return ((AlertPayloadView.Anomaly) mapper.toView(anomaly(payload, 1L, true, false)).payload()).category();
    }

    private String state(boolean deleted, boolean refunded) {
        return mapper.toView(anomaly(WRITER_ANOMALY, 797L, true, deleted, refunded)).transactionState();
    }

    private void assertError(AlertRepository.AlertRow row, String key) {
        assertThatThrownBy(() -> mapper.toView(row))
                .isInstanceOfSatisfying(AlertViewMapper.StoredAlertException.class, e -> {
                    assertThat(e.key()).isEqualTo(key);
                    assertThat(e.alertId()).isEqualTo(row.id());
                    assertThat(e.getMessage()).doesNotContain("987654", "SECRET", "Restaurants", "abc", "{");
                    assertThat(e.getStackTrace()).isEmpty();
                });
    }
}
