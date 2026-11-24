package com.soloproject.backend.global.config;

import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * CORS (API §1.4). Spring Security의 CORS 필터가 이 설정을 쓴다.
 * - 허용 출처: 환경 변수 APP_CORS_ALLOWED_ORIGINS(쉼표 구분, 기본 http://localhost:5173). '*'은 쓰지 않는다.
 * - 쿠키를 쓰지 않으므로 allowCredentials = false.
 * (기존 WebMvcConfigurer 방식·allowCredentials=true 설정을 명세에 맞게 교체함)
 */
@Configuration
public class WebConfig {

    static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    static final List<String> ALLOWED_HEADERS =
            List.of("Authorization", "Content-Type", "Idempotency-Key", "If-Match", "X-Request-Id");
    static final List<String> EXPOSED_HEADERS = List.of("ETag", "X-Request-Id", "Location");

    @Bean
    public CorsConfigurationSource corsConfigurationSource(@Value("${app.cors.allowed-origins}") String origins) {
        List<String> allowedOrigins = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (allowedOrigins.isEmpty() || allowedOrigins.contains("*")) {
            throw new IllegalStateException("APP_CORS_ALLOWED_ORIGINS에는 구체적인 출처를 지정해야 합니다('*' 금지).");
        }
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowedMethods(ALLOWED_METHODS);
        config.setAllowedHeaders(ALLOWED_HEADERS);
        config.setExposedHeaders(EXPOSED_HEADERS);
        config.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }
}
