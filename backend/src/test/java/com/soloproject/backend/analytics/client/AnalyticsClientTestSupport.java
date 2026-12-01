package com.soloproject.backend.analytics.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;

/**
 * AnalyticsClient 테스트 공통: 가짜 토큰, 설정, P4 API 예시 fixture(analytics/tests/fixtures/api_examples, 읽기만 함)와
 * 같은 값의 요청 DTO. 실제 FastAPI·실제 토큰·실제 거래 데이터는 쓰지 않는다.
 */
final class AnalyticsClientTestSupport {

    /** 실행마다 새로 만드는 가짜 토큰 (저장소·설정 파일에 두지 않음) */
    static final String FAKE_TOKEN = "fake-token-" + UUID.randomUUID();
    static final String REQUEST_ID = "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11";
    private static final Path FIXTURES = Path.of("..", "analytics", "tests", "fixtures", "api_examples");

    private AnalyticsClientTestSupport() {
    }

    static String fixture(String name) {
        try {
            return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 운영과 같은 값. 시간이 걸리는 값만 인자로 바꾼다 */
    static AnalyticsProperties properties(String baseUrl, Duration readTimeout, int maxAttempts, Duration retryWait,
                                          int window, int minimumCalls, Duration openWait) {
        return new AnalyticsProperties(baseUrl, FAKE_TOKEN, Duration.ofSeconds(1), readTimeout,
                new AnalyticsProperties.CircuitBreakerSettings(window, minimumCalls, 50f, openWait, 3),
                new AnalyticsProperties.RetrySettings(maxAttempts, retryWait));
    }

    /** 빠른 테스트용: read 2초, 재시도 대기 20ms, 서킷은 운영 값(20/20/50%), OPEN 대기는 인자 */
    static AnalyticsProperties fast(String baseUrl, int maxAttempts, Duration openWait) {
        return properties(baseUrl, Duration.ofSeconds(2), maxAttempts, Duration.ofMillis(20), 20, 20, openWait);
    }

    /** classification_request.json과 같은 값 */
    static ClassificationRequest classificationRequest() {
        return new ClassificationRequest(REQUEST_ID, LocalDate.of(2019, 10, 1), 42,
                List.of(new ClassificationRequest.Target(790, 0, LocalDate.of(2019, 9, 9), "spotify", "Music", 14378,
                        false)),
                List.of(new ClassificationRequest.HistoryItem(700, LocalDate.of(2019, 7, 9), "spotify", "Music", 14378),
                        new ClassificationRequest.HistoryItem(745, LocalDate.of(2019, 8, 9), "spotify", "Music", 14378)));
    }

    /** anomaly_request.json과 같은 값 */
    static AnomalyDetectionRequest anomalyRequest() {
        return new AnomalyDetectionRequest(REQUEST_ID, LocalDate.of(2019, 10, 1), 42,
                List.of(new AnomalyDetectionRequest.Target(797, 1, LocalDate.of(2019, 9, 22), "Restaurants", 176330)),
                List.of(new AnomalyDetectionRequest.BaselineItem(341, LocalDate.of(2018, 9, 25), "Restaurants", 65421)));
    }

    /** forecast_request.json과 같은 값 */
    static ForecastRequest forecastRequest() {
        return new ForecastRequest(REQUEST_ID, LocalDate.of(2019, 10, 1), 42, 7, 3, LocalDate.of(2019, 7, 1),
                LocalDate.of(2019, 9, 30), 92, 92,
                List.of(new ForecastRequest.Transaction(790, LocalDate.of(2019, 9, 9), "spotify", "Spotify", 14378,
                        "FIXED", 9, false)));
    }
}
