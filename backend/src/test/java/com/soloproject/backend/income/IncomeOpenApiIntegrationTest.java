package com.soloproject.backend.income;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 소득 시뮬레이션 API의 OpenAPI 문서 (2026-12-03 P6-7d 개선 WU-C, 이전 급여 시뮬레이션 문서 테스트를 옮김).
 * <b>테스트 DB 사용(TRUNCATE)</b> — 작성·컴파일만, 수동 데이터 보존 기간에는 미실행.
 */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class IncomeOpenApiIntegrationTest extends HttpApiTest {

    @Test
    void incomeSimulationIsDocumentedSecuredAndTheSalaryPathIsGone() {
        JsonNode docs = get("/v3/api-docs").json();
        assertThat(docs.get("paths").has("/api/v1/me/salary-simulations")).isFalse();
        JsonNode op = docs.get("paths").get("/api/v1/me/income-simulations").get("post");
        assertThat(op.get("security").toString()).contains(OpenApiConfig.BEARER);
        assertThat(op.get("responses").propertyNames()).contains("200", "400", "401", "409", "422", "500", "503");
        for (String code : new String[] {"400", "401", "409", "422", "500", "503"}) {
            assertThat(op.get("responses").get(code).toString()).as(code).contains("#/components/schemas/ErrorResponse");
        }
        assertThat(docs.toString()).doesNotContain("INVALID_INCOME_INCREASE", "SalarySimulation");
        assertThat(op.get("responses").get("200").toString()).contains("IncomeSimulationResponseView");
        assertThat(op.get("requestBody").toString()).contains("IncomeSimulationRequest");

        JsonNode schemas = docs.get("components").get("schemas");
        JsonNode req = schemas.get("IncomeSimulationRequest");
        assertThat(req.get("properties").propertyNames()).containsExactlyInAnyOrder("requestedMonthlyIncome", "targetSavings",
                "payCycle", "payday", "payAnchorDate", "workDays");   // X12 유형 전환 필드 추가, expectedMonthlyIncome 요청 필드 없음
        assertThat(req.get("properties").get("payCycle").toString()).contains("IRREGULAR");
        assertThat(req.get("required").toString()).contains("requestedMonthlyIncome");
        JsonNode props = schemas.get("IncomeSimulationResponseView").get("properties");
        assertThat(props.propertyNames()).containsExactlyInAnyOrder("currentMonthlyIncome", "requestedMonthlyIncome",
                "effectiveMonthlyIncome", "simulatedPayAmount", "changeType", "incomeChange", "currentNetCashflow",
                "newNetCashflow", "existingDeficit", "newMonthlyDeficit", "targetSavings", "savingsStatus", "savingsShortfall",
                "monthlySurplusAfterSavings", "requiredExpenseReduction", "extraMonthlyBudget", "extraDailyBudget", "newRunway",
                "forecast", "staleBalance", "expectedMonthlyIncome");   // X12 V1
        assertThat(props.get("newRunway").toString()).contains("RunwayResultView");
        assertThat(props.get("forecast").toString()).contains("ForecastQualityView");
        JsonNode runway = schemas.get("RunwayResultView").get("properties");
        assertThat(runway.has("forecast")).isFalse();
        assertThat(runway.has("staleBalance")).isFalse();
        assertThat(runway.has("monthlyBalances")).isTrue();
        // X12 V7: newRunway에는 새 런웨이 응답 필드 셋을 넣지 않는다
        assertThat(runway.has("incomeBasis") || runway.has("expectedMonthlyIncome") || runway.has("expectedNetCashflow")).isFalse();
    }
}
