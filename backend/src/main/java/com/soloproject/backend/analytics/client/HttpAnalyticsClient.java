package com.soloproject.backend.analytics.client;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.soloproject.backend.analytics.client.dto.AnalyticsErrorResponse;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.web.RequestIdFilter;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link AnalyticsClient} HTTP 구현 (SPEC §1.3~1.4, API §7, AGENTS §2·§6, P5 5-2).
 * <ul>
 *   <li>RestClient + JDK HttpClient(HTTP/1.1). connect 1초, read 3초.</li>
 *   <li>{@code Retry(CircuitBreaker(HTTP 한 번))} 순서. HTTP 시도마다 서킷에 기록된다. 재시도는 일시적 장애에만 1회.</li>
 *   <li>서킷은 연결 실패·타임아웃·5xx만 실패로 센다. 400·401·422·계약 위반은 무시(성공·실패 어느 쪽도 아님).</li>
 *   <li>DB 트랜잭션(읽기 전용 포함) 안에서 부르면 HTTP를 보내기 전에 막는다.</li>
 *   <li>로그에는 경로·분류·상태 코드·오류 코드·요청 ID·시도 수만 남긴다. 토큰·요청/응답 본문·Python 메시지는 남기지 않는다.</li>
 * </ul>
 */
public class HttpAnalyticsClient implements AnalyticsClient {

    public static final String CIRCUIT_BREAKER_NAME = "analytics";
    public static final String TOKEN_HEADER = "X-Internal-Token";
    public static final String CLASSIFICATIONS = "/internal/v1/classifications";
    public static final String ANOMALY_DETECTIONS = "/internal/v1/anomaly-detections";
    public static final String FORECASTS = "/internal/v1/forecasts";

    private static final Logger log = LoggerFactory.getLogger(HttpAnalyticsClient.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,100}$");

    private final AnalyticsProperties properties;
    private final JsonMapper jsonMapper;
    private final AnalyticsResponseParser parser;
    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;

    public HttpAnalyticsClient(AnalyticsProperties properties, JsonMapper jsonMapper) {
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.parser = new AnalyticsResponseParser(jsonMapper);
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(properties.readTimeout());
        this.restClient = RestClient.builder().baseUrl(properties.baseUrl()).requestFactory(factory).build();
        this.circuitBreaker = CircuitBreaker.of(CIRCUIT_BREAKER_NAME, circuitBreakerConfig(properties));
        this.retry = Retry.of(CIRCUIT_BREAKER_NAME, retryConfig(properties));
    }

    static CircuitBreakerConfig circuitBreakerConfig(AnalyticsProperties p) {
        AnalyticsProperties.CircuitBreakerSettings s = p.circuitBreaker();
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(s.slidingWindowSize())
                .minimumNumberOfCalls(s.minimumNumberOfCalls())
                .failureRateThreshold(s.failureRateThreshold())
                .waitDurationInOpenState(s.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(s.permittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                // 일시적 장애만 실패로 센다. 나머지 예외는 무시(성공으로도 세지 않음)한다 (SPEC §1.4 ignoreExceptions)
                .recordException(e -> e instanceof AnalyticsException.Unavailable)
                .ignoreException(e -> !(e instanceof AnalyticsException.Unavailable))
                .build();
    }

    static RetryConfig retryConfig(AnalyticsProperties p) {
        return RetryConfig.custom()
                .maxAttempts(p.retry().maxAttempts())          // 최초 호출 포함
                .waitDuration(p.retry().waitDuration())
                .retryOnException(e -> e instanceof AnalyticsException.Unavailable) // 서킷 차단·4xx·계약 위반은 재시도 안 함
                .build();
    }

    /** 운영 지표·테스트용 (호출마다 새로 만들지 않는 하나의 인스턴스) */
    public CircuitBreaker circuitBreaker() {
        return circuitBreaker;
    }

    public Retry retry() {
        return retry;
    }

    /** 현재 요청의 traceId(MDC, RequestIdFilter가 정제한 값)가 있으면 그것을, 없으면 새 UUID를 요청 ID로 쓴다 */
    public static String newRequestId() {
        String trace = MDC.get(RequestIdFilter.MDC_KEY);
        return trace != null && SAFE_REQUEST_ID.matcher(trace).matches() ? trace : UUID.randomUUID().toString();
    }

    // ================================================================== API

    @Override
    public ClassificationResponse classify(ClassificationRequest request) {
        return execute(CLASSIFICATIONS, request.requestId(), request,
                (body, ctx) -> parser.classification(request, body, ctx));
    }

    @Override
    public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest request) {
        if (request.targets().size() > AnomalyDetectionRequest.MAX_TARGETS
                || request.baseline().size() > AnomalyDetectionRequest.MAX_BASELINE) {
            throw usage(AnalyticsException.UsageReason.REQUEST_LIMIT_EXCEEDED, ANOMALY_DETECTIONS, request.requestId(),
                    "targets must be <= 200 and baseline <= 5000");
        }
        return execute(ANOMALY_DETECTIONS, request.requestId(), request,
                (body, ctx) -> parser.anomaly(request, body, ctx));
    }

    @Override
    public ForecastResponse forecast(ForecastRequest request) {
        return execute(FORECASTS, request.requestId(), request, (body, ctx) -> parser.forecast(request, body, ctx));
    }

    // ================================================================== 호출 공통

    private <T> T execute(String endpoint, String requestId, Object request,
                          BiFunction<byte[], AnalyticsResponseParser.Context, T> parseSuccess) {
        // 호출 방법 확인: HTTP를 보내지 않고 서킷 통계에도 넣지 않는다
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw usage(AnalyticsException.UsageReason.TRANSACTION_ACTIVE, endpoint, requestId,
                    "must not be called inside a database transaction");
        }
        if (requestId == null || !SAFE_REQUEST_ID.matcher(requestId).matches()) {
            throw usage(AnalyticsException.UsageReason.INVALID_REQUEST_ID, endpoint, requestId,
                    "request_id must match [A-Za-z0-9._-]{1,100}");
        }
        if (!properties.configured()) {
            throw usage(AnalyticsException.UsageReason.NOT_CONFIGURED, endpoint, requestId,
                    "app.analytics.base-url and internal token must be configured");
        }
        byte[] payload = jsonMapper.writeValueAsBytes(request);

        Attempts attempts = new Attempts();
        Supplier<T> http = () -> {
            attempts.count++;
            try {
                return send(endpoint, requestId, payload, parseSuccess);
            } catch (AnalyticsException.Unavailable e) {
                attempts.lastFailure = e;
                log.warn("analytics attempt failed endpoint={} kind={} status={} attempt={} requestId={}", endpoint,
                        e.kind(), e.httpStatus(), attempts.count, requestId);
                throw e;
            }
        };
        Supplier<T> decorated = Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(circuitBreaker, http));
        try {
            return decorated.get();
        } catch (CallNotPermittedException e) {
            AnalyticsException.CircuitOpen open = new AnalyticsException.CircuitOpen(endpoint, requestId,
                    attempts.lastFailure, null);
            open.recordAttempts(attempts.count);
            log.warn("analytics call not permitted endpoint={} state={} httpAttempts={} requestId={}", endpoint,
                    circuitBreaker.getState(), attempts.count, requestId);
            throw open;
        } catch (AnalyticsException e) {
            e.recordAttempts(attempts.count);
            logFailure(e);
            throw e;
        }
    }

    private <T> T send(String endpoint, String requestId, byte[] payload,
                       BiFunction<byte[], AnalyticsResponseParser.Context, T> parseSuccess) {
        try {
            return restClient.post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .header(TOKEN_HEADER, properties.internalToken())
                    .header(RequestIdFilter.HEADER, requestId)
                    .body(payload)
                    .exchange((req, res) -> {
                        int status = res.getStatusCode().value();
                        byte[] body = res.getBody().readAllBytes();
                        return handle(endpoint, requestId, status, body, parseSuccess);
                    });
        } catch (ResourceAccessException e) {
            // 원인 예외 메시지에는 주소만 들어 있다. 로그에는 남기지 않고 분류만 쓴다
            AnalyticsFailureKind kind = isTimeout(e) ? AnalyticsFailureKind.TIMEOUT
                    : AnalyticsFailureKind.CONNECTION_FAILURE;
            throw new AnalyticsException.Unavailable(kind, endpoint, requestId, null, e);
        }
    }

    private <T> T handle(String endpoint, String requestId, int status, byte[] body,
                         BiFunction<byte[], AnalyticsResponseParser.Context, T> parseSuccess) {
        AnalyticsResponseParser.Context ctx = new AnalyticsResponseParser.Context(endpoint, requestId, status);
        if (status == 200) {
            return parseSuccess.apply(body, ctx);
        }
        if (status >= 500 && status <= 599) {
            // 본문이 없거나 JSON이 아니어도 일시적 서버 장애다
            throw new AnalyticsException.Unavailable(AnalyticsFailureKind.SERVER_ERROR, endpoint, requestId, status,
                    null);
        }
        AnalyticsFailureKind kind;
        String expectedCode;
        if (status == 400) {
            kind = AnalyticsFailureKind.INVALID_REQUEST;
            expectedCode = "INVALID_REQUEST";
        } else if (status == 401) {
            kind = AnalyticsFailureKind.UNAUTHORIZED;
            expectedCode = "UNAUTHORIZED";
        } else if (status == 422 && FORECASTS.equals(endpoint)) {
            kind = AnalyticsFailureKind.INSUFFICIENT_TRANSACTION_DATA;
            expectedCode = "INSUFFICIENT_TRANSACTION_DATA";
        } else {
            throw ctx.violation("unexpected HTTP status");
        }
        AnalyticsErrorResponse error = parser.errorBody(body);
        if (error == null) {
            throw ctx.violation("error body is not the common error format");
        }
        if (!expectedCode.equals(error.code())) {
            throw ctx.violation("error code does not match HTTP status");
        }
        List<String> fields = error.errors().stream().map(AnalyticsErrorResponse.FieldError::field)
                .filter(f -> f != null).toList();
        throw new AnalyticsException.Rejected(kind, endpoint, requestId, status, error.code(), fields);
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException
                    || t instanceof TimeoutException) {
                return true;
            }
            if (t instanceof IOException io && io.getMessage() != null
                    && io.getMessage().toLowerCase(java.util.Locale.ROOT).contains("timed out")) {
                return true;
            }
        }
        return false;
    }

    private static AnalyticsException.Usage usage(AnalyticsException.UsageReason reason, String endpoint,
                                                  String requestId, String detail) {
        AnalyticsException.Usage e = new AnalyticsException.Usage(reason, endpoint, requestId, detail);
        log.error("analytics client misuse endpoint={} reason={} detail={} requestId={}", endpoint, reason, detail,
                requestId);
        return e;
    }

    private static void logFailure(AnalyticsException e) {
        switch (e.kind()) {
            case CONNECTION_FAILURE, TIMEOUT, SERVER_ERROR ->
                    log.warn("analytics unavailable endpoint={} kind={} httpAttempts={} requestId={}", e.endpoint(),
                            e.kind(), e.httpAttempts(), e.requestId());
            case INSUFFICIENT_TRANSACTION_DATA ->
                    log.info("analytics business result endpoint={} kind={} requestId={}", e.endpoint(), e.kind(),
                            e.requestId());
            case INVALID_REQUEST, UNAUTHORIZED, CONTRACT_VIOLATION ->
                    // Core 버그 또는 설정 오류 (SPEC §1.4, API §7.1). 위반 규칙만 남긴다
                    log.error("analytics contract/config error endpoint={} kind={} detail={} requestId={}", e.endpoint(),
                            e.kind(), e instanceof AnalyticsException.ContractViolation v ? v.violation()
                                    : e instanceof AnalyticsException.Rejected r ? r.errorCode() : "", e.requestId());
            default -> {
                // CIRCUIT_OPEN·USAGE_ERROR는 위에서 이미 기록했다
            }
        }
    }

    /** 한 호출에서 실제로 보낸 HTTP 요청 수와 마지막 일시적 실패 */
    private static final class Attempts {
        private int count;
        private AnalyticsException.Unavailable lastFailure;
    }
}
