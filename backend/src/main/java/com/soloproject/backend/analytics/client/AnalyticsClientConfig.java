package com.soloproject.backend.analytics.client;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.json.JsonMapper;

/**
 * Analytics 클라이언트 등록. 기동할 때 Analytics에 접속하지 않으므로 FastAPI가 꺼져 있어도 컨텍스트는 뜬다.
 * 서킷브레이커·재시도 인스턴스는 클라이언트 빈 하나에 하나씩만 만든다.
 */
@Configuration
@EnableConfigurationProperties(AnalyticsProperties.class)
public class AnalyticsClientConfig {

    @Bean
    public HttpAnalyticsClient analyticsClient(AnalyticsProperties properties, JsonMapper jsonMapper) {
        return new HttpAnalyticsClient(properties, jsonMapper);
    }
}
