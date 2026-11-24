package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.support.HttpApiTest;

/** 예상하지 못한 예외 → 500 INTERNAL_ERROR, 응답에 내부 메시지·스택 트레이스 없음 (AGENTS §7, §9.2) */
@Import(InternalErrorIntegrationTest.FailingController.class)
class InternalErrorIntegrationTest extends HttpApiTest {

    static final String INTERNAL_DETAIL = "internal-detail-7f3a at com.example.Hidden";

    @TestConfiguration
    @RestController
    static class FailingController {
        @GetMapping("/api/v1/test-only/boom")
        String boom() {
            throw new IllegalStateException(INTERNAL_DETAIL);
        }
    }

    @Test
    void unexpectedExceptionReturns500WithoutInternals() {
        String token = signupAndLogin("demo@example.com", "Passw0rd!demo");

        Res res = get("/api/v1/test-only/boom", "Authorization", bearer(token), "X-Request-Id", "trace-500");

        assertThat(res.status()).isEqualTo(500);
        assertThat(res.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(res.json().get("traceId").asString()).isEqualTo("trace-500");
        assertThat(res.body()).doesNotContain("internal-detail-7f3a","IllegalStateException", "com.example", "\tat ");
        assertThat(res.json().propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }
}
