package com.soloproject.backend.analytics.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.anomalyRequest;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.classificationRequest;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.fast;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.fixture;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.forecastRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.support.PostgresIntegrationTest;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring 컨텍스트에서의 AnalyticsClient (테스트 전용 DB, P5 5-2).
 * <ul>
 *   <li>FastAPI 없이 컨텍스트가 뜨고, 운영 설정(application.yml)이 서킷 20/20/50%/30초/3건, 재시도 2회, 타임아웃 1초/3초로 묶인다.</li>
 *   <li>앱의 JsonMapper 빈으로 직렬화해도 P4 요청 fixture와 같다.</li>
 *   <li>DB 트랜잭션(일반·읽기 전용) 안의 호출은 HTTP 없이 막히고 서킷 통계에 남지 않는다.</li>
 * </ul>
 */
class AnalyticsClientIntegrationTest extends PostgresIntegrationTest {

    @Autowired
    private HttpAnalyticsClient beanClient;

    @Autowired
    private AnalyticsProperties properties;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private WireMockServer server;
    private HttpAnalyticsClient client;

    @BeforeEach
    void startWireMock() {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1"));
        server.start();
        client = new HttpAnalyticsClient(fast("http://127.0.0.1:" + server.port(), 2, Duration.ofSeconds(30)),
                jsonMapper);
    }

    @AfterEach
    void stopWireMock() {
        server.stop();
    }

    @Test
    void contextBootsWithoutAnalyticsAndBindsProductionResilienceSettings() {
        assertThat(beanClient).isInstanceOf(AnalyticsClient.class);
        assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(properties.internalToken()).isEmpty();             // test 프로필: 실제 토큰 없음
        assertThat(properties.baseUrl()).isEqualTo("http://127.0.0.1:9");

        CircuitBreakerConfig cb = beanClient.circuitBreaker().getCircuitBreakerConfig();
        assertThat(beanClient.circuitBreaker().getName()).isEqualTo("analytics");
        assertThat(cb.getSlidingWindowType()).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
        assertThat(cb.getSlidingWindowSize()).isEqualTo(20);
        assertThat(cb.getMinimumNumberOfCalls()).isEqualTo(20);
        assertThat(cb.getFailureRateThreshold()).isEqualTo(50f);
        assertThat(cb.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(30_000L);
        assertThat(cb.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
        assertThat(beanClient.retry().getRetryConfig().getMaxAttempts()).isEqualTo(2);
        assertThat(beanClient.retry().getRetryConfig().getIntervalBiFunction().apply(1, null)).isEqualTo(1_000L);

        // 토큰이 없으면 HTTP 없이 설정 오류다 (기동은 정상)
        assertThatThrownBy(() -> beanClient.classify(classificationRequest()))
                .isInstanceOfSatisfying(AnalyticsException.Usage.class,
                        e -> {
                            assertThat(e.kind()).isEqualTo(AnalyticsFailureKind.USAGE_ERROR);
                            assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.NOT_CONFIGURED);
                        });
    }

    @Test
    void applicationJsonMapperSerializesRequestsExactlyLikeTheP4Fixtures() {
        stubOk(HttpAnalyticsClient.CLASSIFICATIONS, "classification_response.json");
        stubOk(HttpAnalyticsClient.ANOMALY_DETECTIONS, "anomaly_response.json");
        stubOk(HttpAnalyticsClient.FORECASTS, "forecast_response.json");

        client.classify(classificationRequest());
        client.detectAnomalies(anomalyRequest());
        client.forecast(forecastRequest());

        server.verify(postRequestedFor(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS))
                .withRequestBody(equalToJson(fixture("classification_request.json"), false, false)));
        server.verify(postRequestedFor(urlEqualTo(HttpAnalyticsClient.ANOMALY_DETECTIONS))
                .withRequestBody(equalToJson(fixture("anomaly_request.json"), false, false)));
        server.verify(postRequestedFor(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .withRequestBody(equalToJson(fixture("forecast_request.json"), false, false)));
    }

    @Test
    void callsInsideReadWriteOrReadOnlyTransactionsAreBlockedBeforeHttp() {
        stubOk(HttpAnalyticsClient.CLASSIFICATIONS, "classification_response.json");
        TransactionTemplate readWrite = new TransactionTemplate(transactionManager);
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);

        for (TransactionTemplate tx : new TransactionTemplate[] {readWrite, readOnly}) {
            assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
                jdbcTemplate.queryForObject("SELECT 1", Integer.class);   // 실제 DB 트랜잭션 안
                client.classify(classificationRequest());
            })).isInstanceOfSatisfying(AnalyticsException.Usage.class, e -> {
                assertThat(e.kind()).isEqualTo(AnalyticsFailureKind.USAGE_ERROR);
                assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.TRANSACTION_ACTIVE);
                assertThat(e.getMessage()).contains("inside a database transaction");
                assertThat(e.httpAttempts()).isZero();
            });
        }
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(client.circuitBreaker().getMetrics().getNumberOfNotPermittedCalls()).isZero();

        // 트랜잭션 밖에서는 정상 호출
        assertThat(client.classify(classificationRequest()).results()).hasSize(1);
        assertThat(server.getAllServeEvents()).hasSize(1);
    }

    private void stubOk(String path, String fixtureName) {
        server.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(fixture(fixtureName))));
    }
}
