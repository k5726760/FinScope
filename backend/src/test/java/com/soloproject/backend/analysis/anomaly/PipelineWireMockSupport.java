package com.soloproject.backend.analysis.anomaly;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.soloproject.backend.analysis.forecast.ForecastOracle;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * P5 5-9 WireMock 파이프라인 공통 (기본 빌드). Analytics 세 엔드포인트만 WireMock 가짜({@code FakeClassifier}·{@code FakeDetector}·
 * {@link ForecastOracle} 예측)이고 나머지는 실제 Core다. 가짜가 기대값과 같은 규칙으로 답하므로 <b>실제 Python 분석의 검증이
 * 아니다</b>: Core의 연결·버전·이벤트·저장·알림 정합성을 본다. 실제 Python은 {@link PipelineEndToEndMeasurement}(선택 실행)가 본다.
 */
abstract class PipelineWireMockSupport extends PipelineScenarioSupport {

    static final OracleForecaster FORECASTER = new OracleForecaster();
    static WireMockServer server;

    @BeforeAll
    static void startServer() {
        server = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1")
                .extensions(AnomalyTestSupport.DETECTOR, AnomalyTestSupport.CLASSIFIER, FORECASTER));
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop();
    }

    @BeforeEach
    void stubs() {
        server.resetAll();
        AnomalyTestSupport.DETECTOR.reset();
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.ANOMALY_DETECTIONS)).willReturn(aResponse()
                .withTransformers(AnomalyTestSupport.FakeDetector.NAME)));
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS)).willReturn(aResponse()
                .withTransformers(AnomalyTestSupport.FakeClassifier.NAME)));
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS)).willReturn(aResponse()
                .withTransformers(OracleForecaster.NAME)));
    }

    @Override
    protected AnalyticsClient analytics() {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + server.port(),
                "fake-token-" + UUID.randomUUID(), Duration.ofSeconds(1), Duration.ofSeconds(3),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
    }

    /** {@link ForecastOracle}로 답하는 가짜 예측 (요청에 담긴 거래만 사용) */
    static final class OracleForecaster implements ResponseDefinitionTransformerV2 {
        static final String NAME = "pipeline-oracle-forecaster";
        private static final JsonMapper JSON = JsonMapper.builder().build();

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            JsonNode req = JSON.readTree(serveEvent.getRequest().getBodyAsString());
            List<ForecastOracle.Tx> txs = new ArrayList<>();
            for (JsonNode t : req.get("transactions")) {
                JsonNode bd = t.get("billing_day");
                txs.add(new ForecastOracle.Tx(t.get("transaction_id").longValue(),
                        LocalDate.parse(t.get("transacted_on").asString()), t.get("normalized_description").asString(),
                        t.get("description").asString(), t.get("amount_krw").longValue(), t.get("expense_type").asString(),
                        bd == null || bd.isNull() ? null : bd.intValue(), t.get("is_anomaly").booleanValue()));
            }
            ForecastOracle.Expected e = ForecastOracle.compute(LocalDate.parse(req.get("as_of_date").asString()),
                    req.get("observed_days").intValue(), req.get("basis_calendar_days").intValue(), txs);
            ObjectNode res = JSON.createObjectNode();
            res.put("analytics_version", "rules-v4.1");
            for (String k : List.of("ledger_version", "analysis_version", "profile_version")) {
                res.put(k, req.get(k).longValue());
            }
            res.put("as_of_date", req.get("as_of_date").asString());
            res.put("target_month", e.targetMonth());
            res.put("predicted_monthly_expense", e.predicted());
            res.put("long_term_monthly_expense", e.longTerm());
            res.put("fixed_monthly_total", e.fixedTotal());
            res.put("variable_daily_average", e.dailyAverage());
            ArrayNode s = res.putArray("fixed_schedule");
            e.schedule().forEach(i -> s.addObject().put("name", i.name()).put("amount", i.amount())
                    .put("billing_day", i.billingDay()));
            res.put("anomaly_total", e.anomalyTotal());
            res.put("observed_days", e.observedDays());
            res.put("coverage_ratio", e.coverage());
            res.put("low_confidence", e.lowConfidence());
            return ResponseDefinitionBuilder.responseDefinition().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(JSON.writeValueAsString(res)).build();
        }
    }
}
