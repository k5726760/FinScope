package com.soloproject.backend.runway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** P6-3 런웨이 API의 OpenAPI 문서 (문서를 켠 local 프로필과 같은 설정). 응답 본문은 {@code RunwayApiIntegrationTest}가 실제로 확인한다 */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class RunwayOpenApiIntegrationTest extends HttpApiTest {

    @Test
    void runwayEndpointsAreDocumentedSecuredAndUseTheCommonErrorSchema() {
        JsonNode docs = get("/v3/api-docs").json();
        JsonNode getOp = docs.get("paths").get("/api/v1/me/runway").get("get");
        JsonNode postOp = docs.get("paths").get("/api/v1/me/runway/simulations").get("post");
        for (JsonNode op : new JsonNode[] {getOp, postOp}) {
            assertThat(op.get("security").toString()).contains(OpenApiConfig.BEARER);
            assertThat(op.get("responses").propertyNames()).contains("200", "401", "409", "422", "500", "503");
            assertThat(op.get("responses").get("200").toString()).contains("RunwayResponseView");
            assertThat(op.get("responses").get("503").toString()).contains("#/components/schemas/ErrorResponse");
        }
        assertThat(postOp.get("responses").get("400").toString()).contains("#/components/schemas/ErrorResponse");
        assertThat(postOp.get("requestBody").toString()).contains("RunwaySimulationRequest");

        JsonNode schemas = docs.get("components").get("schemas");
        assertThat(schemas.get("RunwaySimulationRequest").get("properties").propertyNames())
                .containsExactlyInAnyOrder("currentBalance", "payCycle", "payAmount", "payday", "payAnchorDate", "workDays",
                        "expectedMonthlyIncome");   // X11 workDays, X12 expectedMonthlyIncome 추가
        JsonNode props = schemas.get("RunwayResponseView").get("properties");
        assertThat(props.propertyNames()).containsExactlyInAnyOrder("status", "monthlyIncome", "longTermMonthlyExpense",
                "netCashflow", "startDate", "depletionDate", "depletionMonth", "depletesBeyondHorizon", "shortageDate",
                "minBalance", "recoveryDate", "runwayDays", "runwayMonths", "monthlyBalances", "forecast",
                "staleBalance", "incomeBasis", "expectedMonthlyIncome", "expectedNetCashflow");   // X12 V7 추가
        assertThat(props.get("incomeBasis").toString()).contains("CONFIRMED");
        assertThat(props.get("expectedNetCashflow").toString()).contains("integer");
        assertThat(props.get("runwayMonths").get("type").toString()).contains("string");
        assertThat(props.get("minBalance").get("type").toString()).contains("integer");
        assertThat(props.get("forecast").toString()).contains("ForecastQualityView");
        assertThat(docs.get("paths").toString()).doesNotContain("\"name\":\"jwt\"");
    }
}
