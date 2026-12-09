package com.soloproject.backend.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * P6-2 예측 API의 OpenAPI 문서 (문서가 켜진 local 프로필과 같은 설정, {@code OpenApiDocsEnabledIntegrationTest}와 같은 컨텍스트).
 * 실제 HTTP + 테스트 전용 DB. 응답 본문 계약 자체는 {@code ForecastApiIntegrationTest}가 실제 응답으로 확인한다.
 */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class ForecastOpenApiIntegrationTest extends HttpApiTest {

    @Test
    void forecastEndpointIsDocumentedSecuredAndUsesTheCommonErrorSchema() {
        JsonNode docs = get("/v3/api-docs").json();
        JsonNode op = docs.get("paths").get("/api/v1/me/forecast").get("get");
        assertThat(op.get("security").toString()).contains(OpenApiConfig.BEARER);
        JsonNode responses = op.get("responses");
        assertThat(responses.propertyNames()).contains("200", "401", "409", "422", "500", "503");
        for (String code : new String[] {"401", "409", "422", "500", "503"}) {
            assertThat(responses.get(code).toString()).as(code).contains("#/components/schemas/ErrorResponse");
        }
        assertThat(responses.get("200").toString()).contains("ForecastResponseView");
        assertThat(responses.get("503").get("description").asString()).contains("ANALYSIS_IN_PROGRESS");
        assertThat(responses.get("409").get("description").asString()).contains("DATA_CHANGED");

        JsonNode props = docs.get("components").get("schemas").get("ForecastResponseView").get("properties");
        assertThat(props.propertyNames()).contains("asOfDate", "targetMonth", "resultTargetMonth", "snapshotMonth",
                "dataAsOfDate", "predictedMonthlyExpense", "resultPredictedMonthlyExpense", "fixedBreakdownAvailable",
                "fixedMonthlyTotal", "fixedSchedule", "dailyAverageScope", "variableDailyAverage", "totalDailyAverage",
                "fallbackReason", "analysisIntegrity", "forecastRefreshFailed", "generatedAt", "computedAt",
                "staleBalance");
        assertThat(props.get("variableDailyAverage").get("type").toString()).contains("string");
        assertThat(props.get("coverageRatio").get("type").toString()).contains("string");
        assertThat(props.get("predictedMonthlyExpense").get("type").toString()).contains("integer");
        // P6-2 당시에는 쓰는 API가 없어 스키마가 없었다. P6-3부터 런웨이 응답의 forecast가 이 스키마를 쓴다
        assertThat(docs.get("components").get("schemas").get("ForecastQualityView").get("properties").propertyNames())
                .contains("source", "fallbackReason", "degraded", "lowConfidence", "dailyAverageScope", "targetMonth",
                        "resultTargetMonth", "snapshotMonth", "dataAsOfDate", "generatedAt", "computedAt",
                        "analysisIntegrity", "forecastRefreshFailed");
        assertThat(docs.get("paths").toString()).doesNotContain("\"name\":\"jwt\"");
    }
}
