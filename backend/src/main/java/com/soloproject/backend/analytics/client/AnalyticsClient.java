package com.soloproject.backend.analytics.client;

import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;

/**
 * 내부 Analytics API 호출 (API §7, AGENTS §6). 모든 Analytics 호출은 이 인터페이스로만 한다.
 * <ul>
 *   <li>DB 트랜잭션 안에서 부르면 HTTP를 보내기 전에 {@link AnalyticsException.Usage}로 막는다 (AGENTS §2).</li>
 *   <li>응답은 요청과 대조해 검증한 뒤 돌려준다(버전·거래 ID·형식). 어긋나면 {@link AnalyticsException.ContractViolation}.</li>
 *   <li>실패는 모두 {@link AnalyticsException}이고 {@link AnalyticsException#kind()}로 구분한다.</li>
 * </ul>
 */
public interface AnalyticsClient {

    ClassificationResponse classify(ClassificationRequest request);

    AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest request);

    ForecastResponse forecast(ForecastRequest request);
}
