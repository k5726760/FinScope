package com.soloproject.backend.analysis.classify;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

/**
 * CLASSIFY 분할 한도 ({@code app.analysis.classify.*}, P5 5-4 D6). 값은 가짜 데이터 실측으로 정했다(PLAN P5 5-4 기록).
 * Python 계약에는 건수 제한이 없지만 read timeout(3초) 안에 끝나야 하므로 요청 하나의 대상 수·pool 수(대상 + 이력)를 묶는다.
 */
@Configuration
@EnableConfigurationProperties(ClassificationConfig.Limits.class)
public class ClassificationConfig {

    /**
     * @param maxTargetsPerRequest 요청 하나의 최대 대상 수
     * @param maxPoolPerRequest    요청 하나의 최대 pool 수(대상 + 이력). 한 대상의 창(같은 가맹점 3개월)이 이보다 크면 안전하게 나눌 수 없어 실패로 처리한다
     */
    @ConfigurationProperties("app.analysis.classify")
    public record Limits(@DefaultValue("500") int maxTargetsPerRequest,
                         @DefaultValue("2000") int maxPoolPerRequest) {

        public Limits {
            if (maxTargetsPerRequest < 1 || maxPoolPerRequest < maxTargetsPerRequest) {
                throw new IllegalArgumentException("app.analysis.classify: need 1 <= max-targets <= max-pool");
            }
        }
    }
}
