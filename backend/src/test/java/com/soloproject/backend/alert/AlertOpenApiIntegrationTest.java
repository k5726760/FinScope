package com.soloproject.backend.alert;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** P6-5 알림 API의 OpenAPI 문서 (문서를 켠 local 프로필과 같은 설정). 응답 본문은 {@code AlertApiIntegrationTest}가 실제로 확인한다 */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class AlertOpenApiIntegrationTest extends HttpApiTest {

    @Test
    void alertEndpointsAreDocumentedSecuredAndMatchTheContract() {
        JsonNode docs = get("/v3/api-docs").json();
        JsonNode listOp = docs.get("paths").get("/api/v1/me/alerts").get("get");
        JsonNode readOp = docs.get("paths").get("/api/v1/me/alerts/{alertId}/read").get("patch");
        for (JsonNode op : new JsonNode[] {listOp, readOp}) {
            assertThat(op.get("security").toString()).contains(OpenApiConfig.BEARER);
            assertThat(op.get("responses").get("401").toString()).contains("#/components/schemas/ErrorResponse");
            assertThat(op.get("responses").get("500").toString()).contains("#/components/schemas/ErrorResponse");
            assertThat(op.get("responses").get("400").toString()).contains("#/components/schemas/ErrorResponse");
        }
        assertThat(listOp.get("responses").propertyNames()).containsExactlyInAnyOrder("200", "400", "401", "403", "500", "503");   // X6: 403 EMAIL_NOT_VERIFIED 추가, 2026-12-29: 점검 503 설명 추가
        assertThat(listOp.get("responses").get("200").toString()).contains("AlertPage");
        assertThat(readOp.get("responses").propertyNames()).containsExactlyInAnyOrder("204", "400", "401", "403", "404", "500", "503");   // X6: 403 추가, 2026-12-29: 점검 503 설명 추가
        assertThat(readOp.get("responses").get("404").toString()).contains("#/components/schemas/ErrorResponse");
        assertThat(readOp.has("requestBody")).isFalse();

        JsonNode params = listOp.get("parameters");
        assertThat(params.findValuesAsString("name")).containsExactlyInAnyOrder("unreadOnly", "limit", "cursor");
        for (JsonNode p : params) {
            assertThat(p.get("in").asString()).isEqualTo("query");
            assertThat(p.path("required").asBoolean(false)).isFalse();
            JsonNode s = p.get("schema");
            switch (p.get("name").asString()) {
                case "unreadOnly" -> {
                    assertThat(s.get("type").toString()).contains("boolean");
                    assertThat(s.get("default").asBoolean()).isFalse();
                }
                case "limit" -> {
                    assertThat(s.get("type").toString()).contains("integer");
                    assertThat(s.get("default").asInt()).isEqualTo(50);
                    assertThat(s.get("minimum").asInt()).isEqualTo(1);
                    assertThat(s.get("maximum").asInt()).isEqualTo(100);
                }
                default -> assertThat(s.get("type").toString()).contains("string");
            }
        }

        JsonNode schemas = docs.get("components").get("schemas");
        assertThat(schemas.get("AlertPage").get("properties").propertyNames())
                .containsExactlyInAnyOrder("items", "nextCursor", "hasNext");
        JsonNode view = schemas.get("AlertView").get("properties");
        assertThat(view.propertyNames()).containsExactlyInAnyOrder("id", "alertType", "alertDate", "message",
                "transactionId", "payload", "transactionDeleted", "transactionState", "isRead", "createdAt");
        assertThat(view.get("transactionDeleted").toString()).contains("null");
        assertThat(view.get("transactionState").toString()).contains("ACTIVE", "REFUNDED", "DELETED", "null");
        assertThat(view.get("transactionId").toString()).contains("null");
        assertThat(view.get("payload").toString()).contains("AnomalyAlertPayload", "DailyBudgetAlertPayload");
        assertThat(view.get("createdAt").toString()).contains("date-time");
        assertThat(props(schemas, "AnomalyAlertPayload").propertyNames())
                .containsExactlyInAnyOrder("amount", "anomalyScore", "category");
        assertThat(props(schemas, "AnomalyAlertPayload").get("category").toString()).contains("string", "null");
        assertThat(props(schemas, "AnomalyAlertPayload").get("amount").get("type").toString())
                .contains("integer");
        assertThat(props(schemas, "AnomalyAlertPayload").get("anomalyScore").toString())
                .contains("string", "null");
        assertThat(props(schemas, "DailyBudgetAlertPayload").propertyNames())
                .containsExactlyInAnyOrder("spent", "budget", "over", "budgetBasis");   // X12 budgetBasis 추가
        assertThat(props(schemas, "DailyBudgetAlertPayload").get("budgetBasis").toString()).contains("CONFIRMED", "EXPECTED_INCOME");
        assertThat(docs.get("paths").toString()).doesNotContain("\"name\":\"jwt\"");
    }

    /** springdoc은 sealed 인터페이스 구현 record를 allOf [인터페이스, 자기 필드]로 문서화한다 */
    private static JsonNode props(JsonNode schemas, String name) {
        JsonNode s = schemas.get(name);
        if (s.has("properties")) {
            return s.get("properties");
        }
        for (JsonNode part : s.get("allOf")) {
            if (part.has("properties")) {
                return part.get("properties");
            }
        }
        throw new AssertionError(name + " has no properties");
    }
}
