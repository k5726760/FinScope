package com.soloproject.backend.analysis.anomaly;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;

/**
 * ANOMALY 분할 한도 ({@code app.analysis.anomaly.*}, P5 5-5 K5).
 * <ul>
 *   <li>요청당 targets·baseline 배열 건수는 Analytics 계약 한도(200, 5,000, API §7.4) 이하만 허용한다.</li>
 *   <li>{@code maxWorkPerRequest}: 요청 하나의 대상별 기준 분포 건수 합 Σn(t). Python은 대상마다 기준 분포 전체로 정확한 분산을
 *       계산하므로 계산량이 Σn(t)에 비례한다. read timeout(3초) 안에 끝나도록 실측으로 정했다: 192,000 (같은 창 4,800건 × 대상 40건 요청의 HTTP 427~511ms, 3회. 목표 1.5초의 절반 이하인 가장 큰 측정값, 2026-11-27).</li>
 *   <li>운영 값은 {@code maxBaselinePerRequest = 5000}, {@code maxWorkPerRequest ≥ 5000}이어야 n(t) ≤ 5,000인 대상을 언제나 단독
 *       요청으로 보낼 수 있다. 시험용으로 더 작게 두면 그런 대상이 있는 이벤트는 BASELINE_TOO_LARGE가 아니라
 *       {@code INPUT_TOO_LARGE}로 실패한다(업무 결과와 설정 한계를 구분).</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(AnomalyConfig.Limits.class)
public class AnomalyConfig {

    /** 대상 하나의 기준 분포가 이보다 크면 BASELINE_TOO_LARGE (SPEC §3.C, API §7.4 baseline 한도와 같다). 설정값이 아니다 */
    public static final int BASELINE_TOO_LARGE_ABOVE = AnomalyDetectionRequest.MAX_BASELINE;

    @ConfigurationProperties("app.analysis.anomaly")
    public record Limits(@DefaultValue("200") int maxTargetsPerRequest,
                         @DefaultValue("5000") int maxBaselinePerRequest,
                         @DefaultValue("192000") long maxWorkPerRequest) {

        public Limits {
            if (maxTargetsPerRequest < 1 || maxTargetsPerRequest > AnomalyDetectionRequest.MAX_TARGETS
                    || maxBaselinePerRequest < 1 || maxBaselinePerRequest > AnomalyDetectionRequest.MAX_BASELINE
                    || maxWorkPerRequest < 1) {
                throw new IllegalArgumentException(
                        "app.analysis.anomaly: need 1 <= max-targets <= 200, 1 <= max-baseline <= 5000, max-work >= 1");
            }
        }
    }
}
