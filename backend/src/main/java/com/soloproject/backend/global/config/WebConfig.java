package com.soloproject.backend.global.config;

import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.handler.MappedInterceptor;

import com.soloproject.backend.account.password.PasswordVerificationRequest;
import com.soloproject.backend.account.withdrawal.WithdrawalRequest;
import com.soloproject.backend.admin.dto.RoleChangeRequest;
import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.PasswordResetVerificationRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.global.ratelimit.RateLimitInterceptor;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;
import com.soloproject.backend.notice.dto.NoticeRequest;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * CORS (API §1.4). Spring Security의 CORS 필터가 이 설정을 쓴다.
 * - 허용 출처: 환경 변수 APP_CORS_ALLOWED_ORIGINS(쉼표 구분, 기본 http://localhost:5173). '*'은 쓰지 않는다.
 * - 쿠키를 쓰지 않으므로 allowCredentials = false.
 * (기존 WebMvcConfigurer 방식·allowCredentials=true 설정을 명세에 맞게 교체함)
 * <p>
 * 요청 본문 DTO 6종(F7의 5종 + PX X3 비밀번호 변경)의 알 수 없는 필드 거부 (2026-12-04 P6-7d 개선 F7, 선택지 C): 전역 Jackson 설정은 바꾸지 않고,
 * Spring Boot가 구성한 JSON 변환기에 이 타입들만 읽을 때 쓰는 엄격한 매퍼를 등록한다({@code registerMappersForType}).
 * 엄격한 매퍼는 Boot 매퍼를 그대로 복사({@code rebuild})한 뒤 {@code FAIL_ON_UNKNOWN_PROPERTIES}만 켠 것이라 모듈·날짜 설정·
 * 필드별 금액 역직렬화기는 같다. 알 수 없는 필드는 {@code PropertyBindingException} → 기존 분류기
 * ({@code InputErrorClassifier#fromUnreadable})가 400 INVALID_REQUEST·UNSUPPORTED_FIELD로 바꾼다. 역직렬화는 첫 오류에서 멈추므로
 * 오류는 하나만 돌려준다(사용자 승인). 그 밖의 타입·응답 직렬화는 기존 매퍼 그대로다.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    /**
     * 알 수 없는 필드를 거부하는 요청 본문 DTO (F7). 이미 JsonNode로 직접 검사하는 소득·런웨이·거래 PATCH 본문과 PY Y1 내 정보 수정
     * ({@code PATCH /api/v1/me}, 누락과 null 구분) 본문은 제외(지원하지 않는 필드는 각 파서가 400으로 거부한다).
     * PX X3에서 비밀번호 변경 요청을 추가했다(API §9 새 요청 DTO는 엄격).
     * PX X8(2026-12-11 D7): X7 역할 변경 요청(등록 누락 보완)과 공지 생성·수정 요청을 추가했다. 운영 Controller의 모든 {@code @RequestBody}
     * 타입이 여기 있거나 JsonNode 예외인지 {@code StrictRequestBodyCompletenessUnitTest}가 확인한다.
     * PX X9: 점검 안내 등록·수정 요청과 점검 모드 변경 요청을 추가했다.
     * PY Y3: 회원 탈퇴 요청을 추가했다. 2026-12-24: 현재 비밀번호 확인 요청을 추가했다.
     */
    static final List<Class<?>> STRICT_BODY_TYPES = List.of(SignupRequest.class, LoginRequest.class, ProfileRequest.class,
            CreateTransactionRequest.class, ExpenseTypeRequest.class, PasswordChangeRequest.class,
            PasswordResetRequest.class, PasswordResetConfirmRequest.class, EmailVerificationConfirmRequest.class,
            RoleChangeRequest.class, NoticeRequest.class, MaintenanceWindowRequest.class, ServiceModeRequest.class,
            WithdrawalRequest.class, PasswordVerificationRequest.class, PasswordResetVerificationRequest.class);

    /** JSON 변환기의 기본 지원 형식과 같게 둔다. 등록한 타입은 여기 없는 형식이면 이 변환기로 읽지 않는다 */
    static final List<MediaType> STRICT_MEDIA_TYPES = List.of(MediaType.APPLICATION_JSON, new MediaType("application", "*+json"));

    static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    static final List<String> ALLOWED_HEADERS =
            List.of("Authorization", "Content-Type", "Idempotency-Key", "If-Match", "X-Request-Id");
    /** Retry-After: PX X1부터 503 RESOURCE_BUSY 등에서 브라우저가 읽을 수 있게 노출한다(API §1.3) */
    static final List<String> EXPOSED_HEADERS = List.of("ETag", "X-Request-Id", "Location", "Retry-After");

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

    /**
     * 요청 제한 인터셉터 (PX X2, SPEC §10.3 검사 순서 2·3). {@code /api/**}의 모든 핸들러에 걸리지만 {@code @RateLimited}가 붙은 메서드만 센다.
     * Spring MVC가 {@link MappedInterceptor} 빈을 핸들러 매핑에 자동 등록한다(이 클래스의 기본 생성자·기존 설정은 그대로).
     */
    @Bean
    public MappedInterceptor rateLimitMappedInterceptor(RateLimitInterceptor interceptor) {
        return new MappedInterceptor(new String[] {"/api/**"}, interceptor);
    }

    /**
     * 변환기 목록이 다 만들어진 뒤(Boot가 등록한 JSON 변환기 포함) 각 변환기에 적용된다. Spring 7의 새 방식이며
     * 이전 {@code extendMessageConverters}는 제거 예정(deprecated for removal)이라 쓰지 않는다.
     */
    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        builder.configureMessageConverters(WebConfig::strictIfJson);
    }

    static void strictIfJson(HttpMessageConverter<?> converter) {
        if (converter instanceof JacksonJsonHttpMessageConverter json) {
            registerStrictMappers(json);
        }
    }

    /** Boot 매퍼를 복사해 알 수 없는 필드만 실패로 바꾼 매퍼를 {@link #STRICT_BODY_TYPES}에 등록한다 */
    static void registerStrictMappers(JacksonJsonHttpMessageConverter converter) {
        JsonMapper strict = converter.getMapper().rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        for (Class<?> type : STRICT_BODY_TYPES) {
            converter.registerMappersForType(type, mappers -> STRICT_MEDIA_TYPES.forEach(m -> mappers.put(m, strict)));
        }
    }
}
