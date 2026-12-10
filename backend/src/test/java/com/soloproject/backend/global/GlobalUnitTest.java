package com.soloproject.backend.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.soloproject.backend.global.config.WebConfig;
import com.soloproject.backend.global.validation.Utf8MaxBytesValidator;
import com.soloproject.backend.global.web.RequestIdFilter;

/** 단위 테스트: 요청 ID, UTF-8 바이트 제한, CORS 설정 규칙 */
class GlobalUnitTest {

    @Test
    void requestIdKeepsSafeValueAndReplacesUnsafeOnes() {
        assertThat(RequestIdFilter.resolve("c0a8012e-7f3d-4b8e")).isEqualTo("c0a8012e-7f3d-4b8e");
        assertThat(RequestIdFilter.resolve(null)).matches("[0-9a-f-]{36}");
        assertThat(RequestIdFilter.resolve("")).matches("[0-9a-f-]{36}");
        assertThat(RequestIdFilter.resolve("abc\r\nFAKE-LOG")).matches("[0-9a-f-]{36}");
        assertThat(RequestIdFilter.resolve("x".repeat(101))).matches("[0-9a-f-]{36}");
        assertThat(RequestIdFilter.resolve("x".repeat(100))).hasSize(100);
    }

    @Test
    void utf8ByteLimitCountsBytesNotCharacters() {
        Utf8MaxBytesValidator v = new Utf8MaxBytesValidator();
        v.initialize(new com.soloproject.backend.global.validation.Utf8MaxBytes() {
            @Override public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return com.soloproject.backend.global.validation.Utf8MaxBytes.class;
            }
            @Override public int value() { return 72; }
            @Override public String message() { return ""; }
            @Override public Class<?>[] groups() { return new Class<?>[0]; }
            @SuppressWarnings("unchecked")
            @Override public Class<? extends jakarta.validation.Payload>[] payload() {
                return (Class<? extends jakarta.validation.Payload>[]) new Class<?>[0];
            }
        });
        assertThat(v.isValid("a".repeat(72), null)).isTrue();
        assertThat(v.isValid("a".repeat(73), null)).isFalse();
        assertThat(v.isValid("가".repeat(24), null)).isTrue();   // 72 bytes
        assertThat(v.isValid("가".repeat(25), null)).isFalse();  // 75 bytes, 25 chars
        assertThat(v.isValid(null, null)).isTrue();
    }

    @Test
    void corsUsesConfiguredOriginsWithoutCredentialsAndRejectsWildcard() {
        UrlBasedCorsConfigurationSource source = (UrlBasedCorsConfigurationSource)
                new WebConfig().corsConfigurationSource("http://localhost:5173, https://app.example.com");
        CorsConfiguration c = source.getCorsConfigurations().get("/api/**");

        assertThat(c.getAllowedOrigins()).containsExactly("http://localhost:5173", "https://app.example.com");
        assertThat(c.getAllowCredentials()).isFalse();
        assertThat(c.getAllowedHeaders()).containsExactly("Authorization", "Content-Type", "Idempotency-Key",
                "If-Match", "X-Request-Id");
        assertThat(c.getExposedHeaders()).containsExactly("ETag", "X-Request-Id", "Location", "Retry-After");

        assertThatThrownBy(() -> new WebConfig().corsConfigurationSource("*")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new WebConfig().corsConfigurationSource(" ")).isInstanceOf(IllegalStateException.class);
    }
}
