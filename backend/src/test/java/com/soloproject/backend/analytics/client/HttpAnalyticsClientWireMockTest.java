package com.soloproject.backend.analytics.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.FAKE_TOKEN;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.REQUEST_ID;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.anomalyRequest;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.classificationRequest;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.fast;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.fixture;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.forecastRequest;
import static com.soloproject.backend.analytics.client.AnalyticsClientTestSupport.properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link HttpAnalyticsClient} 단위 테스트 (Spring 컨텍스트·DB 없음, AGENTS §8 "Analytics 장애 재현: WireMock").
 * WireMock은 127.0.0.1 동적 포트, 토큰은 실행마다 만든 가짜 값, 데이터는 P4 API 예시 fixture와 가짜 값만 쓴다.
 * 테스트마다 새 클라이언트(= 새 서킷브레이커)를 만들고 WireMock 스텁·요청 기록을 지운다.
 */
class HttpAnalyticsClientWireMockTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static WireMockServer server;

    private ListAppender<ILoggingEvent> logs;

    @BeforeAll
    static void startServer() {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1"));
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop();
    }

    @BeforeEach
    void resetServerAndCaptureLogs() {
        server.resetAll();
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(HttpAnalyticsClient.class)).addAppender(logs);
    }

    @AfterEach
    void detachLogs() {
        ((Logger) LoggerFactory.getLogger(HttpAnalyticsClient.class)).detachAppender(logs);
    }

    // ================================================================== helpers

    private static String baseUrl() {
        return "http://127.0.0.1:" + server.port();
    }

    private static HttpAnalyticsClient client() {
        return client(2);
    }

    private static HttpAnalyticsClient client(int maxAttempts) {
        return new HttpAnalyticsClient(fast(baseUrl(), maxAttempts, Duration.ofSeconds(30)), JSON);
    }

    private static void stub(String path, int status, String body) {
        server.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private static int requests(String path) {
        return server.countRequestsMatching(postRequestedFor(urlEqualTo(path)).build()).getCount();
    }

    private static JsonNode lastRequestBody() {
        return JSON.readTree(server.getAllServeEvents().getFirst().getRequest().getBodyAsString());
    }

    private static String classificationBody(String results) {
        return "{\"analytics_version\":\"rules-v4.1\",\"ledger_version\":42,\"results\":[" + results + "]}";
    }

    private static String anomalyBody(String results) {
        return "{\"analytics_version\":\"rules-v4.1\",\"ledger_version\":42,\"results\":[" + results + "]}";
    }

    private static final String CLS_790 =
            "{\"transaction_id\":790,\"version\":0,\"expense_type\":\"FIXED\",\"classification_reason\":\"RECURRING_PATTERN\",\"billing_day\":9}";

    /** forecast_response.json의 한 필드를 바꾼 본문 */
    private static String forecastWith(String field, String json) {
        JsonNode root = JSON.readTree(fixture("forecast_response.json"));
        ((tools.jackson.databind.node.ObjectNode) root).set(field, JSON.readTree(json));
        return JSON.writeValueAsString(root);
    }

    private static String forecastWithout(String field) {
        JsonNode root = JSON.readTree(fixture("forecast_response.json"));
        ((tools.jackson.databind.node.ObjectNode) root).remove(field);
        return JSON.writeValueAsString(root);
    }

    private static AnalyticsException.ContractViolation violation(Runnable call) {
        List<AnalyticsException.ContractViolation> caught = new ArrayList<>();
        assertThatThrownBy(call::run).isInstanceOfSatisfying(AnalyticsException.ContractViolation.class, e -> {
            assertThat(e.kind()).isEqualTo(AnalyticsFailureKind.CONTRACT_VIOLATION);
            caught.add(e);
        });
        return caught.getFirst();
    }

    private static <E extends AnalyticsException> void throwsKind(Runnable call, Class<E> type,
                                                                  AnalyticsFailureKind kind, Consumer<E> more) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(type, e -> {
            assertThat(e.kind()).isEqualTo(kind);
            more.accept(e);
        });
    }

    private static int closedPort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    // ================================================================== 정상 계약

    @Nested
    class Contract {

        @Test
        void classificationSendsFixtureRequestWithHeadersAndParsesFixtureResponse() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, fixture("classification_response.json"));

            ClassificationResponse r = client().classify(classificationRequest());

            server.verify(1, postRequestedFor(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS))
                    .withHeader(HttpAnalyticsClient.TOKEN_HEADER, equalTo(FAKE_TOKEN))
                    .withHeader("X-Request-Id", equalTo(REQUEST_ID))
                    .withHeader("Content-Type", equalTo("application/json"))
                    .withRequestBody(equalToJson(fixture("classification_request.json"), false, false)));
            assertThat(r.analyticsVersion()).isEqualTo("rules-v4.1");
            assertThat(r.ledgerVersion()).isEqualTo(42);
            assertThat(r.results()).containsExactly(
                    new ClassificationResponse.Result(790, 0, "FIXED", "RECURRING_PATTERN", 9));
        }

        @Test
        void anomalySendsFixtureRequestAndKeepsDecimalStringsExactly() {
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, fixture("anomaly_response.json"));

            AnomalyDetectionResponse r = client().detectAnomalies(anomalyRequest());

            server.verify(1, postRequestedFor(urlEqualTo(HttpAnalyticsClient.ANOMALY_DETECTIONS))
                    .withRequestBody(equalToJson(fixture("anomaly_request.json"), false, false)));
            AnomalyDetectionResponse.Result res = r.results().getFirst();
            assertThat(res.isAnomaly()).isTrue();
            assertThat(res.anomalyReason()).isEqualTo("Z_SCORE");
            assertThat(res.anomalyScore().toPlainString()).isEqualTo("5.746");
            assertThat(res.sampleSize()).isEqualTo(45);
            assertThat(res.sampleMean().toPlainString()).isEqualTo("37559.02");
            assertThat(res.sampleStd().toPlainString()).isEqualTo("24151.30");
        }

        @Test
        void forecastSendsFixtureRequestAndParsesAmountsAsBigInteger() {
            stub(HttpAnalyticsClient.FORECASTS, 200, fixture("forecast_response.json"));

            ForecastResponse r = client().forecast(forecastRequest());

            server.verify(1, postRequestedFor(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                    .withRequestBody(equalToJson(fixture("forecast_request.json"), false, false)));
            assertThat(r.predictedMonthlyExpense()).isEqualTo(BigInteger.valueOf(2839248));
            assertThat(r.longTermMonthlyExpense()).isEqualTo(BigInteger.valueOf(2823473));
            assertThat(r.fixedMonthlyTotal()).isEqualTo(BigInteger.valueOf(1969874));
            assertThat(r.variableDailyAverage().toPlainString()).isEqualTo("28044.30");
            assertThat(r.coverageRatio().toPlainString()).isEqualTo("1.00");
            assertThat(r.fixedSchedule()).containsExactly(
                    new ForecastResponse.FixedScheduleItem("Spotify", BigInteger.valueOf(14378), 9));
            assertThat(r.anomalyTotal()).isEqualTo(BigInteger.valueOf(431154));
            assertThat(r.targetMonth()).isEqualTo("2019-10");
            assertThat(r.asOfDate()).isEqualTo(LocalDate.of(2019, 10, 1));
            assertThat(r.lowConfidence()).isFalse();
            assertThat(r.withinSafeIntegerRange()).isTrue();
        }

        @Test
        void requestIsSnakeCaseAndNullableFieldsAreSentAsExplicitNull() {
            stub(HttpAnalyticsClient.FORECASTS, 200, fixture("forecast_response.json"));
            ForecastRequest base = forecastRequest();
            ForecastRequest request = new ForecastRequest(base.requestId(), base.asOfDate(), 42, 7, 3, base.basisStart(),
                    base.basisEnd(), 92, 92, List.of(new ForecastRequest.Transaction(791, LocalDate.of(2019, 9, 10),
                    "cafe", "Cafe", 4500, "VARIABLE", null, true)));

            client().forecast(request);

            JsonNode tx = lastRequestBody().get("transactions").get(0);
            assertThat(tx.has("billing_day")).isTrue();
            assertThat(tx.get("billing_day").isNull()).isTrue();
            assertThat(tx.get("is_anomaly").booleanValue()).isTrue();
            assertThat(lastRequestBody().has("basis_calendar_days")).isTrue();
            assertThat(lastRequestBody().propertyNames()).allMatch(n -> n.equals(n.toLowerCase()));
        }

        @Test
        void userOverriddenTargetIsSentAndMustNotBeReturned() {
            ClassificationRequest base = classificationRequest();
            ClassificationRequest request = new ClassificationRequest(base.requestId(), base.asOfDate(), 42,
                    List.of(base.targets().getFirst(), new ClassificationRequest.Target(791, 3, LocalDate.of(2019, 9, 9),
                            "gym", "Sports", 50000, true)), base.history());
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790));

            assertThat(client().classify(request).results()).hasSize(1);
            assertThat(lastRequestBody().get("targets").get(1).get("is_user_overridden").booleanValue()).isTrue();

            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790 + ","
                    + "{\"transaction_id\":791,\"version\":3,\"expense_type\":\"VARIABLE\",\"classification_reason\":\"DEFAULT\",\"billing_day\":null}"));
            assertThat(violation(() -> client().classify(request)).violation()).contains("user-overridden");
        }

        @Test
        void variableResultWithNullBillingDayAndAllAnomalyOutcomesArePreserved() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(
                    "{\"transaction_id\":790,\"version\":0,\"expense_type\":\"VARIABLE\",\"classification_reason\":\"DEFAULT\",\"billing_day\":null}"));
            assertThat(client().classify(classificationRequest()).results().getFirst().billingDay()).isNull();

            AnomalyDetectionRequest request = new AnomalyDetectionRequest(REQUEST_ID, LocalDate.of(2019, 10, 1), 42,
                    List.of(target(1), target(2), target(3), target(4), target(5)), List.of());
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, anomalyBody(String.join(",",
                    result(1, true, "\"Z_SCORE\"", "\"72104091423297.222\"", 5199, "\"1.00\"", "\"0.01\""),
                    result(2, false, "null", "\"-72104091423297.222\"", 5199, "\"999999999999.00\"", "\"0.01\""),
                    result(3, false, "null", "\"-0.532\"", 12, "\"100.00\"", "\"10.00\""),
                    result(4, false, "\"INSUFFICIENT_SAMPLES\"", "null", 9, "null", "null"),
                    result(5, false, "\"ZERO_VARIANCE\"", "null", 10, "\"13900.00\"", "\"0.00\""))));

            List<AnomalyDetectionResponse.Result> r = client().detectAnomalies(request).results();

            assertThat(r.get(0).anomalyScore()).isEqualTo(new BigDecimal("72104091423297.222"));
            assertThat(r.get(1).anomalyScore()).isEqualTo(new BigDecimal("-72104091423297.222"));
            assertThat(r.get(1).isAnomaly()).isFalse();
            assertThat(r.get(1).anomalyReason()).isNull();
            assertThat(r.get(2).anomalyScore().toPlainString()).isEqualTo("-0.532");
            assertThat(r.get(3).anomalyScore()).isNull();
            assertThat(r.get(3).sampleMean()).isNull();
            assertThat(r.get(4).anomalyScore()).isNull();
            assertThat(r.get(4).sampleStd().toPlainString()).isEqualTo("0.00");
        }
    }

    private static AnomalyDetectionRequest.Target target(long id) {
        return new AnomalyDetectionRequest.Target(id, 0, LocalDate.of(2019, 9, 22), "Restaurants", 1000);
    }

    private static String result(long id, boolean anomaly, String reason, String score, int n, String mean,
                                 String std) {
        return "{\"transaction_id\":" + id + ",\"version\":0,\"is_anomaly\":" + anomaly + ",\"anomaly_reason\":" + reason
                + ",\"anomaly_score\":" + score + ",\"sample_size\":" + n + ",\"sample_mean\":" + mean
                + ",\"sample_std\":" + std + "}";
    }

    // ================================================================== HTTP 오류·타임아웃

    @Nested
    class Errors {

        @Test
        void status400IsInvalidRequestWithFieldNamesOnlyAndNoRetry() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 400, "{\"code\":\"INVALID_REQUEST\",\"message\":\"요청이 내부 API 계약과 다릅니다.\","
                    + "\"timestamp\":\"2026-11-26T10:00:00+09:00\",\"trace_id\":\"" + REQUEST_ID + "\","
                    + "\"errors\":[{\"field\":\"targets.0.amount_krw\",\"reason\":\"Input should be greater than or equal to 1\"}]}");
            HttpAnalyticsClient client = client();

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.Rejected.class,
                    AnalyticsFailureKind.INVALID_REQUEST, e -> {
                        assertThat(e.httpStatus()).isEqualTo(400);
                        assertThat(e.errorCode()).isEqualTo("INVALID_REQUEST");
                        assertThat(e.errorFields()).containsExactly("targets.0.amount_krw");
                        assertThat(e.httpAttempts()).isEqualTo(1);
                        assertThat(e.getMessage()).doesNotContain("Input should", "계약과");
                    });
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(1);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        }

        @Test
        void status401IsUnauthorizedAndNotRetried() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"내부 인증에 실패했습니다.\","
                    + "\"timestamp\":\"2026-11-26T10:00:00+09:00\",\"trace_id\":\"x\",\"errors\":[]}");
            HttpAnalyticsClient client = client();

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.Rejected.class,
                    AnalyticsFailureKind.UNAUTHORIZED, e -> assertThat(e.errorFields()).isEmpty());
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(1);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        }

        @Test
        void forecast422IsBusinessResultFromFixtureAndNotRetried() {
            stub(HttpAnalyticsClient.FORECASTS, 422, fixture("error.json"));
            HttpAnalyticsClient client = client();

            throwsKind(() -> client.forecast(forecastRequest()), AnalyticsException.Rejected.class,
                    AnalyticsFailureKind.INSUFFICIENT_TRANSACTION_DATA,
                    e -> assertThat(e.errorCode()).isEqualTo("INSUFFICIENT_TRANSACTION_DATA"));
            assertThat(requests(HttpAnalyticsClient.FORECASTS)).isEqualTo(1);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        }

        @Test
        void status422OnClassificationIsNotInTheContract() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 422, fixture("error.json"));
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("unexpected HTTP status");
        }

        @Test
        void status500IsRetriedOnceThenUnavailable() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 500, "{\"code\":\"INTERNAL_ERROR\",\"message\":\"x\",\"errors\":[]}");
            HttpAnalyticsClient client = client();

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.SERVER_ERROR, e -> {
                        assertThat(e.httpStatus()).isEqualTo(500);
                        assertThat(e.httpAttempts()).isEqualTo(2);
                    });
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(2);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(2);
        }

        @Test
        void serverErrorWithoutJsonOrBodyIsStillTransient() {
            server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS))
                    .willReturn(aResponse().withStatus(502).withHeader("Content-Type", "text/html").withBody("<html>bad gateway</html>")));
            throwsKind(() -> client(1).classify(classificationRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.SERVER_ERROR, e -> assertThat(e.httpStatus()).isEqualTo(502));

            server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS)).willReturn(aResponse().withStatus(503)));
            throwsKind(() -> client(1).classify(classificationRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.SERVER_ERROR, e -> assertThat(e.httpStatus()).isEqualTo(503));
        }

        @Test
        void connectionRefusedIsConnectionFailureAndRetried() throws Exception {
            HttpAnalyticsClient client = new HttpAnalyticsClient(
                    fast("http://127.0.0.1:" + closedPort(), 2, Duration.ofSeconds(30)), JSON);

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.CONNECTION_FAILURE, e -> {
                        assertThat(e.httpStatus()).isNull();
                        assertThat(e.httpAttempts()).isEqualTo(2);
                    });
            assertThat(client.circuitBreaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(2);
        }

        @Test
        void connectionResetIsConnectionFailure() {
            server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS))
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
            throwsKind(() -> client(1).classify(classificationRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.CONNECTION_FAILURE, e -> assertThat(e.httpAttempts()).isEqualTo(1));
        }

        /** 운영 설정(connect 1초, read 3초, 재시도 1회)으로 5초 지연: 시도마다 3초에서 끊고 재시도도 같은 이유로 실패 */
        @Test
        void fiveSecondDelayHitsThreeSecondReadTimeoutOnEachOfTwoAttempts() {
            server.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(fixture("forecast_response.json"))
                    .withFixedDelay(5000)));
            HttpAnalyticsClient client = new HttpAnalyticsClient(properties(baseUrl(), Duration.ofSeconds(3), 2,
                    Duration.ofMillis(20), 20, 20, Duration.ofSeconds(30)), JSON);

            long start = System.nanoTime();
            throwsKind(() -> client.forecast(forecastRequest()), AnalyticsException.Unavailable.class,
                    AnalyticsFailureKind.TIMEOUT, e -> assertThat(e.httpAttempts()).isEqualTo(2));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertThat(elapsed).isBetween(Duration.ofMillis(5900), Duration.ofMillis(9000));
            assertThat(requests(HttpAnalyticsClient.FORECASTS)).isEqualTo(2);
        }
    }

    // ================================================================== 비정상 오류 응답·응답 계약 위반

    @Nested
    class ContractViolations {

        @Test
        void invalidOrEmptyJsonOn200IsViolationWithoutRetryOrCircuitRecord() {
            HttpAnalyticsClient client = client();
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, "{\"analytics_version\":");
            assertThat(violation(() -> client.classify(classificationRequest())).violation()).contains("not valid JSON");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, "");
            assertThat(violation(() -> client.classify(classificationRequest())).violation()).contains("empty");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, "[]");
            assertThat(violation(() -> client.classify(classificationRequest())).violation()).contains("$ must be an object");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200,
                    "{\"analytics_version\":\"a\",\"analytics_version\":\"b\",\"ledger_version\":42,\"results\":[]}");
            violation(() -> client.classify(classificationRequest()));   // 중복 키

            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(4);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        }

        @Test
        void errorStatusWithWrongCodeOrUnparsableBodyIsViolation() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 400, "{\"code\":\"UNAUTHORIZED\",\"errors\":[]}");
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("does not match HTTP status");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 401, "Unauthorized");
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("common error format");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 400, "");
            violation(() -> client().classify(classificationRequest()));
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 404, "{\"code\":\"RESOURCE_NOT_FOUND\",\"errors\":[]}");
            assertThat(violation(() -> client().classify(classificationRequest())).httpStatus()).isEqualTo(404);
        }

        @Test
        void missingRequiredFieldAndMissingNullableFieldAreViolations() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, "{\"analytics_version\":\"rules-v4.1\",\"results\":[" + CLS_790 + "]}");
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("$.ledger_version is missing");
            // billing_day는 null일 수 있지만 필드 자체는 있어야 한다
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(
                    "{\"transaction_id\":790,\"version\":0,\"expense_type\":\"VARIABLE\",\"classification_reason\":\"DEFAULT\"}"));
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("billing_day is missing");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWithout("low_confidence"));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, anomalyBody(
                    "{\"transaction_id\":797,\"version\":1,\"is_anomaly\":false,\"anomaly_reason\":\"INSUFFICIENT_SAMPLES\",\"anomaly_score\":null,\"sample_size\":3,\"sample_mean\":null}"));
            assertThat(violation(() -> client().detectAnomalies(anomalyRequest())).violation())
                    .contains("sample_std is missing");
        }

        @Test
        void versionsMustEchoTheRequest() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200,
                    "{\"analytics_version\":\"rules-v4.1\",\"ledger_version\":41,\"results\":[" + CLS_790 + "]}");
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("ledger_version");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("\"version\":0", "\"version\":1")));
            assertThat(violation(() -> client().classify(classificationRequest())).violation())
                    .contains("requested target version");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("profile_version", "4"));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("analysis_version", "6"));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, fixture("anomaly_response.json").replace("\"version\":1", "\"version\":2"));
            violation(() -> client().detectAnomalies(anomalyRequest()));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("analytics_version", "\"  \""));
            violation(() -> client().forecast(forecastRequest()));
        }

        @Test
        void transactionIdsMustBeUniqueRequestedAndComplete() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790 + "," + CLS_790));
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("duplicated");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(""));
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("missing requested");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790 + ","
                    + CLS_790.replace("790", "700")));   // history의 거래는 대상이 아니다
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("not requested");
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, anomalyBody(""));
            violation(() -> client().detectAnomalies(anomalyRequest()));
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, fixture("anomaly_response.json").replace("797", "341"));
            violation(() -> client().detectAnomalies(anomalyRequest()));
        }

        @Test
        void enumsDecimalStringsAndIntegerTypesAreStrict() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("\"FIXED\"", "\"OTHER\"")));
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("unknown value");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("RECURRING_PATTERN", "DEFAULT")));
            violation(() -> client().classify(classificationRequest()));   // FIXED + DEFAULT
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("\"billing_day\":9", "\"billing_day\":32")));
            violation(() -> client().classify(classificationRequest()));
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("\"version\":0", "\"version\":0.0")));
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("must be an integer");
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("790", "\"790\"")));
            violation(() -> client().classify(classificationRequest()));

            for (String bad : new String[] {"5.746", "\"5.7\"", "\"5.7460\"", "\"1e3\"", "\"5,746\"", "\" 5.746\""}) {
                stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200,
                        fixture("anomaly_response.json").replace("\"5.746\"", bad));
                violation(() -> client().detectAnomalies(anomalyRequest()));
            }
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("variable_daily_average", "28044.30"));   // JSON 숫자
            assertThat(violation(() -> client().forecast(forecastRequest())).violation()).contains("must be a string");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("variable_daily_average", "\"28044\""));
            assertThat(violation(() -> client().forecast(forecastRequest())).violation()).contains("decimal string");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("low_confidence", "\"false\""));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("as_of_date", "\"2019/10/01\""));
            violation(() -> client().forecast(forecastRequest()));
        }

        @Test
        void integersOutsideLongOrIntRangeAreViolationsForIdsAndCounts() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, classificationBody(CLS_790.replace("790", "9223372036854775808")));
            assertThat(violation(() -> client().classify(classificationRequest())).violation()).contains("out of range");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("observed_days", "2147483648"));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("fixed_schedule",
                    "[{\"name\":\"Spotify\",\"amount\":1000000000000,\"billing_day\":9}]"));   // AmountKrw 상한 초과
            violation(() -> client().forecast(forecastRequest()));
        }

        @Test
        void forecastAmountsBeyondLongAreKeptExactlyAndReportedAsOutOfSafeRange() {
            String huge = "99999999999999999999999999";
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("predicted_monthly_expense", huge));

            ForecastResponse r = client().forecast(forecastRequest());

            assertThat(r.predictedMonthlyExpense()).isEqualTo(new BigInteger(huge));
            assertThat(r.withinSafeIntegerRange()).isFalse();

            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("anomaly_total", "9007199254740992"));
            assertThat(client().forecast(forecastRequest()).withinSafeIntegerRange()).isFalse();
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("anomaly_total", "9007199254740991"));
            assertThat(client().forecast(forecastRequest()).withinSafeIntegerRange()).isTrue();
        }

        @Test
        void negativeForecastAmountsAndDailyAverageAreViolations() {
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("predicted_monthly_expense", "-1"));
            assertThat(violation(() -> client().forecast(forecastRequest())).violation()).contains("must not be negative");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("variable_daily_average", "\"-0.01\""));
            assertThat(violation(() -> client().forecast(forecastRequest())).violation()).contains("must not be negative");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("coverage_ratio", "\"-1.00\""));
            violation(() -> client().forecast(forecastRequest()));
        }

        @Test
        void forecastDatesAndObservedDaysMustMatchTheRequest() {
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("target_month", "\"2019-09\""));
            assertThat(violation(() -> client().forecast(forecastRequest())).violation()).contains("target_month");
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("as_of_date", "\"2019-10-02\""));
            violation(() -> client().forecast(forecastRequest()));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("observed_days", "91"));
            violation(() -> client().forecast(forecastRequest()));
        }

        @Test
        void anomalyResultConsistencyRules() {
            String[][] cases = {
                    {"true", "null", "\"5.746\"", "45", "\"1.00\"", "\"1.00\""},                   // 이상인데 사유 없음
                    {"false", "\"Z_SCORE\"", "\"5.746\"", "45", "\"1.00\"", "\"1.00\""},            // Z_SCORE인데 이상 아님
                    {"true", "\"Z_SCORE\"", "\"2.499\"", "45", "\"1.00\"", "\"1.00\""},             // 이상인데 2.5 미만
                    {"true", "\"Z_SCORE\"", "null", "45", "\"1.00\"", "\"1.00\""},                  // 이상인데 점수 없음
                    {"false", "null", "null", "45", "\"1.00\"", "\"1.00\""},                        // 판정했는데 점수 없음
                    {"false", "\"INSUFFICIENT_SAMPLES\"", "\"1.000\"", "3", "null", "null"},        // 판정 불가인데 점수
                    {"false", "\"INSUFFICIENT_SAMPLES\"", "null", "3", "\"1.00\"", "\"1.00\""},     // 표본 부족인데 평균
                    {"false", "\"ZERO_VARIANCE\"", "null", "10", "\"1.00\"", "\"1.00\""},           // 분산 0인데 표준편차
                    {"false", "\"BASELINE_TOO_LARGE\"", "null", "10", "\"1.00\"", "\"1.00\""},      // Core만 정하는 사유
                    {"true", "\"Z_SCORE\"", "\"1000000000000000.000\"", "45", "\"1.00\"", "\"1.00\""}, // 정수부 16자리
            };
            for (String[] c : cases) {
                stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, anomalyBody(
                        "{\"transaction_id\":797,\"version\":1,\"is_anomaly\":" + c[0] + ",\"anomaly_reason\":" + c[1]
                                + ",\"anomaly_score\":" + c[2] + ",\"sample_size\":" + c[3] + ",\"sample_mean\":" + c[4]
                                + ",\"sample_std\":" + c[5] + "}"));
                violation(() -> client().detectAnomalies(anomalyRequest()));
            }
        }
    }

    // ================================================================== 호출 방법 오류 (HTTP 없음)

    @Nested
    class Usage {

        @Test
        void requestLimitsInvalidRequestIdAndMissingTokenAreRejectedBeforeHttp() {
            List<AnomalyDetectionRequest.Target> targets = new ArrayList<>();
            for (int i = 1; i <= 201; i++) {
                targets.add(target(i));
            }
            HttpAnalyticsClient client = client();
            throwsKind(() -> client.detectAnomalies(new AnomalyDetectionRequest(REQUEST_ID, LocalDate.of(2019, 10, 1),
                    42, targets, List.of())), AnalyticsException.Usage.class, AnalyticsFailureKind.USAGE_ERROR,
                    e -> assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.REQUEST_LIMIT_EXCEEDED));
            List<AnomalyDetectionRequest.BaselineItem> baseline = new ArrayList<>();
            for (int i = 1; i <= 5001; i++) {
                baseline.add(new AnomalyDetectionRequest.BaselineItem(10_000 + i, LocalDate.of(2019, 1, 1), "Restaurants", 1));
            }
            throwsKind(() -> client.detectAnomalies(new AnomalyDetectionRequest(REQUEST_ID, LocalDate.of(2019, 10, 1),
                    42, List.of(target(1)), baseline)), AnalyticsException.Usage.class, AnalyticsFailureKind.USAGE_ERROR,
                    e -> assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.REQUEST_LIMIT_EXCEEDED));
            ClassificationRequest base = classificationRequest();
            throwsKind(() -> client.classify(new ClassificationRequest("bad id\r\n", base.asOfDate(), 42, base.targets(),
                    base.history())), AnalyticsException.Usage.class, AnalyticsFailureKind.USAGE_ERROR,
                    e -> assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.INVALID_REQUEST_ID));
            HttpAnalyticsClient noToken = new HttpAnalyticsClient(new AnalyticsProperties(baseUrl(), "", Duration.ofSeconds(1),
                    Duration.ofSeconds(3), new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                    new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), JSON);
            throwsKind(() -> noToken.classify(classificationRequest()), AnalyticsException.Usage.class,
                    AnalyticsFailureKind.USAGE_ERROR, e -> {
                        assertThat(e.httpAttempts()).isZero();
                        assertThat(e.reason()).isEqualTo(AnalyticsException.UsageReason.NOT_CONFIGURED);
                    });

            assertThat(server.getAllServeEvents()).isEmpty();
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
            assertThat(noToken.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
        }
    }

    // ================================================================== 재시도·서킷브레이커

    @Nested
    class RetryAndCircuitBreaker {

        @Test
        void retriesOnceAfter500AndSucceeds() {
            server.stubFor(stubInScenario(Scenario.STARTED, "second").willReturn(aResponse().withStatus(500)));
            server.stubFor(stubInScenario("second", "second").willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(fixture("classification_response.json"))));
            HttpAnalyticsClient client = client();

            assertThat(client.classify(classificationRequest()).results()).hasSize(1);

            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(2);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(1);
        }

        private MappingBuilder stubInScenario(String state, String next) {
            return post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS)).inScenario("retry")
                    .whenScenarioStateIs(state).willSetStateTo(next);
        }

        @Test
        void businessAndContractErrorsAreNeitherRetriedNorCountedEvenOverTwentyCalls() {
            HttpAnalyticsClient client = client();
            stub(HttpAnalyticsClient.FORECASTS, 422, fixture("error.json"));
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 400, "{\"code\":\"INVALID_REQUEST\",\"errors\":[]}");
            stub(HttpAnalyticsClient.ANOMALY_DETECTIONS, 200, "not json");
            for (int i = 0; i < 10; i++) {
                assertThatThrownBy(() -> client.forecast(forecastRequest())).isInstanceOf(AnalyticsException.Rejected.class);
                assertThatThrownBy(() -> client.classify(classificationRequest())).isInstanceOf(AnalyticsException.Rejected.class);
                assertThatThrownBy(() -> client.detectAnomalies(anomalyRequest()))
                        .isInstanceOf(AnalyticsException.ContractViolation.class);
            }
            assertThat(server.getAllServeEvents()).hasSize(30);   // 재시도 없음
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(client.circuitBreaker().getMetrics().getNumberOfBufferedCalls()).isZero();
            assertThat(client.circuitBreaker().getMetrics().getNumberOfNotPermittedCalls()).isZero();
        }

        /** 최소 호출 20건: 실패 19건은 OPEN이 아니고, 20번째 실패에서 OPEN. 재시도 없는 설정으로 HTTP 시도 수 = 호출 수 */
        @Test
        void opensOnlyAfterMinimumTwentyCalls() {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 500, "");
            HttpAnalyticsClient client = client(1);
            for (int i = 0; i < 19; i++) {
                assertThatThrownBy(() -> client.classify(classificationRequest()))
                        .isInstanceOf(AnalyticsException.Unavailable.class);
            }
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThatThrownBy(() -> client.classify(classificationRequest()))
                    .isInstanceOf(AnalyticsException.Unavailable.class);
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        @Test
        void opensAtExactlyFiftyPercentButNotBelow() {
            HttpAnalyticsClient below = client(1);
            runMixed(below, 11, 9);
            assertThat(below.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);

            HttpAnalyticsClient atHalf = client(1);
            runMixed(atHalf, 10, 10);
            assertThat(atHalf.circuitBreaker().getMetrics().getFailureRate()).isEqualTo(50f);
            assertThat(atHalf.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        private void runMixed(HttpAnalyticsClient client, int successes, int failures) {
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, fixture("classification_response.json"));
            for (int i = 0; i < successes; i++) {
                client.classify(classificationRequest());
            }
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 500, "");
            for (int i = 0; i < failures; i++) {
                assertThatThrownBy(() -> client.classify(classificationRequest()))
                        .isInstanceOf(AnalyticsException.Unavailable.class);
            }
        }

        @Test
        void openCircuitSendsNoHttpAndReportsZeroAttempts() {
            HttpAnalyticsClient client = client();
            client.circuitBreaker().transitionToOpenState();
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, fixture("classification_response.json"));

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.CircuitOpen.class,
                    AnalyticsFailureKind.CIRCUIT_OPEN, e -> {
                        assertThat(e.httpAttempts()).isZero();
                        assertThat(e.lastFailure()).isNull();
                    });
            assertThat(server.getAllServeEvents()).isEmpty();
            assertThat(client.circuitBreaker().getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(1);
        }

        @Test
        void halfOpenPermitsExactlyThreeTrialCalls() {
            CircuitBreaker cb = client().circuitBreaker();
            cb.transitionToOpenState();
            cb.transitionToHalfOpenState();
            assertThat(cb.tryAcquirePermission()).isTrue();
            assertThat(cb.tryAcquirePermission()).isTrue();
            assertThat(cb.tryAcquirePermission()).isTrue();
            assertThat(cb.tryAcquirePermission()).isFalse();
        }

        /** OPEN 대기(테스트 설정 200ms) 뒤 첫 호출이 HALF_OPEN으로 바꾸고, 시험 호출 3건이 성공하면 CLOSED */
        @Test
        void halfOpenSuccessesCloseTheCircuitAfterTheWaitDuration() throws Exception {
            HttpAnalyticsClient client = new HttpAnalyticsClient(fast(baseUrl(), 1, Duration.ofMillis(200)), JSON);
            client.circuitBreaker().transitionToOpenState();
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 200, fixture("classification_response.json"));
            assertThatThrownBy(() -> client.classify(classificationRequest()))
                    .isInstanceOf(AnalyticsException.CircuitOpen.class);
            Thread.sleep(300);

            client.classify(classificationRequest());
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
            client.classify(classificationRequest());
            client.classify(classificationRequest());
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(3);
        }

        @Test
        void halfOpenFailuresReopenTheCircuit() throws Exception {
            HttpAnalyticsClient client = new HttpAnalyticsClient(fast(baseUrl(), 1, Duration.ofMillis(200)), JSON);
            client.circuitBreaker().transitionToOpenState();
            Thread.sleep(300);
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 500, "");
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> client.classify(classificationRequest()))
                        .isInstanceOf(AnalyticsException.Unavailable.class);
            }
            assertThat(client.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThatThrownBy(() -> client.classify(classificationRequest()))
                    .isInstanceOf(AnalyticsException.CircuitOpen.class);
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(3);
        }

        /** 첫 HTTP 실패로 서킷이 열려 재시도가 차단돼도 실제 실패 1건(시도 수·마지막 실패)이 남는다 */
        @Test
        void firstRealFailureThenRetryBlockedKeepsTheRealFailure() {
            HttpAnalyticsClient client = new HttpAnalyticsClient(properties(baseUrl(), Duration.ofSeconds(2), 2,
                    Duration.ofMillis(20), 1, 1, Duration.ofSeconds(30)), JSON);
            stub(HttpAnalyticsClient.CLASSIFICATIONS, 500, "");

            throwsKind(() -> client.classify(classificationRequest()), AnalyticsException.CircuitOpen.class,
                    AnalyticsFailureKind.CIRCUIT_OPEN, e -> {
                        assertThat(e.httpAttempts()).isEqualTo(1);
                        assertThat(e.lastFailure()).isNotNull();
                        assertThat(e.lastFailure().kind()).isEqualTo(AnalyticsFailureKind.SERVER_ERROR);
                        assertThat(e.lastFailure().httpStatus()).isEqualTo(500);
                    });
            assertThat(requests(HttpAnalyticsClient.CLASSIFICATIONS)).isEqualTo(1);
        }
    }

    // ================================================================== 로그·민감정보

    @Nested
    class Logging {

        @Test
        void logsAndExceptionMessagesNeverContainTokenBodiesOrPythonMessages() throws Exception {
            String secretDescription = "private-merchant-" + java.util.UUID.randomUUID();
            ForecastRequest base = forecastRequest();
            ForecastRequest request = new ForecastRequest(base.requestId(), base.asOfDate(), 42, 7, 3, base.basisStart(),
                    base.basisEnd(), 92, 92, List.of(new ForecastRequest.Transaction(790, LocalDate.of(2019, 9, 9),
                    secretDescription, secretDescription, 14378, "FIXED", 9, false)));
            String pythonMessage = "python-detail-" + java.util.UUID.randomUUID();
            List<Throwable> thrown = new ArrayList<>();
            HttpAnalyticsClient client = client();

            stub(HttpAnalyticsClient.FORECASTS, 400, "{\"code\":\"INVALID_REQUEST\",\"message\":\"" + pythonMessage
                    + "\",\"errors\":[{\"field\":\"transactions\",\"reason\":\"" + pythonMessage + "\"}]}");
            catchInto(thrown, () -> client.forecast(request));
            stub(HttpAnalyticsClient.FORECASTS, 500, "{\"message\":\"" + pythonMessage + " " + FAKE_TOKEN + "\"}");
            catchInto(thrown, () -> client.forecast(request));
            stub(HttpAnalyticsClient.FORECASTS, 200, "{\"broken\":\"" + pythonMessage + " " + secretDescription);
            catchInto(thrown, () -> client.forecast(request));
            stub(HttpAnalyticsClient.FORECASTS, 200, forecastWith("fixed_schedule",
                    "[{\"name\":\"" + secretDescription + "\",\"amount\":0,\"billing_day\":9}]"));
            catchInto(thrown, () -> client.forecast(request));
            HttpAnalyticsClient refused = new HttpAnalyticsClient(fast("http://127.0.0.1:" + closedPort(), 2,
                    Duration.ofSeconds(30)), JSON);
            catchInto(thrown, () -> refused.forecast(request));

            assertThat(thrown).hasSize(5);
            assertThat(logs.list).isNotEmpty();
            for (ILoggingEvent event : logs.list) {
                assertThat(event.getFormattedMessage()).doesNotContain(FAKE_TOKEN, secretDescription, pythonMessage);
                assertThat(event.getThrowableProxy()).as("stack traces are not logged").isNull();
            }
            for (Throwable t : thrown) {
                for (Throwable c = t; c != null; c = c.getCause()) {
                    assertThat(String.valueOf(c.getMessage())).doesNotContain(FAKE_TOKEN, secretDescription, pythonMessage);
                }
            }
            assertThat(client.toString()).doesNotContain(FAKE_TOKEN);
            assertThat(fast(baseUrl(), 2, Duration.ofSeconds(30)).toString()).doesNotContain(FAKE_TOKEN).contains("***");
        }

        private void catchInto(List<Throwable> sink, Runnable call) {
            try {
                call.run();
            } catch (AnalyticsException e) {
                sink.add(e);
            }
        }
    }
}
