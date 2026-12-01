package com.soloproject.backend.analytics.client;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 내부 Analytics 호출 설정 ({@code app.analytics.*}, SPEC §1.3, AGENTS §6, P5 Q3).
 * 토큰은 환경 변수 {@code ANALYTICS_INTERNAL_TOKEN}으로만 받는다. 비어 있어도 애플리케이션은 기동하고, 호출할 때 설정 오류가 된다.
 *
 * @param baseUrl        Analytics 기본 주소 (예: http://127.0.0.1:8000)
 * @param internalToken  {@code X-Internal-Token} 값. {@link #toString()}에 나오지 않는다
 * @param connectTimeout 연결 타임아웃 (1초)
 * @param readTimeout    응답 타임아웃 (3초)
 */
@ConfigurationProperties("app.analytics")
public record AnalyticsProperties(@DefaultValue("http://127.0.0.1:8000") String baseUrl,
                                  @DefaultValue("") String internalToken,
                                  @DefaultValue("1s") Duration connectTimeout,
                                  @DefaultValue("3s") Duration readTimeout,
                                  @DefaultValue CircuitBreakerSettings circuitBreaker,
                                  @DefaultValue RetrySettings retry) {

    /** 서킷브레이커 "analytics" (최근 20건 중 실패율 50% 이상이면 OPEN, 30초 뒤 HALF_OPEN, 시험 호출 3건) */
    public record CircuitBreakerSettings(@DefaultValue("20") int slidingWindowSize,
                                         @DefaultValue("20") int minimumNumberOfCalls,
                                         @DefaultValue("50") float failureRateThreshold,
                                         @DefaultValue("30s") Duration waitDurationInOpenState,
                                         @DefaultValue("3") int permittedNumberOfCallsInHalfOpenState) {
    }

    /**
     * @param maxAttempts  최초 호출을 포함한 최대 HTTP 시도 수 (2 = 재시도 1회)
     * @param waitDuration 재시도 전 대기 시간. SPEC §1.3 "지수 백오프"는 재시도가 1회라 첫 간격 하나뿐이고,
     *                     SCHEMA §7 선점 산정식의 "백오프 약 1초"에 맞춰 1초로 둔다
     */
    public record RetrySettings(@DefaultValue("2") int maxAttempts, @DefaultValue("1s") Duration waitDuration) {
    }

    public boolean configured() {
        return baseUrl != null && !baseUrl.isBlank() && internalToken != null && !internalToken.isBlank();
    }

    @Override
    public String toString() { // 내부 토큰을 로그·예외 메시지에 남기지 않는다 (AGENTS §5)
        return "AnalyticsProperties[baseUrl=" + baseUrl + ", internalToken=***, connectTimeout=" + connectTimeout
                + ", readTimeout=" + readTimeout + ", circuitBreaker=" + circuitBreaker + ", retry=" + retry + "]";
    }
}
