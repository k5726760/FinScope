package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ContextConfiguration;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 민감정보 로그 차단 (2026-12-04 P6-7d 개선 F2) — 실제 HTTP + 테스트 전용 DB.
 * <p>
 * 원인: bootRun에만 있는 DevTools가 {@code spring.mvc.log-resolved-exception=true}를 가장 낮은 우선순위로 더해, 처리된 예외(입력 검증 실패)를
 * Spring이 WARN으로 남기면서 거부값을 평문으로 기록했다. 테스트 클래스패스에는 DevTools가 없으므로, 같은 기본값을 같은 위치(addLast,
 * 이름 {@code devtools})에 넣어 그 상황을 재현하고 저장소 설정({@code application.yml})이 이기는지 본다.
 * 값은 모두 검증용 가상 문자열(canary)이며 실제 비밀값이 아니다.
 */
@ExtendWith(OutputCaptureExtension.class)
@ContextConfiguration(initializers = SensitiveLogIntegrationTest.DevtoolsLikeDefaults.class)
class SensitiveLogIntegrationTest extends HttpApiTest {

    private static final String CANARY_PASSWORD = "F2Canary비밀번호Pw";
    private static final String CANARY_TOKEN = "F2CanaryHeader.F2CanaryPayload.F2CanarySignature";
    private static final String CANARY_DESCRIPTION = "F2-canary-거래설명-7q";
    private static final String CANARY_AMOUNT = "F2-canary-amount-3x";

    /** DevTools와 같은 방식으로 개발 기본값을 가장 낮은 우선순위에 더한다 (spring-boot-devtools 4.1.2 동작) */
    static class DevtoolsLikeDefaults implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext ctx) {
            ctx.getEnvironment().getPropertySources().addLast(new MapPropertySource("devtools", Map.of(
                    "spring.mvc.log-resolved-exception", "true",
                    "spring.web.error.include-stacktrace", "always",
                    "spring.web.error.include-message", "always",
                    "spring.web.error.include-binding-errors", "always")));
        }
    }

    @Autowired
    private ConfigurableEnvironment environment;

    @Test
    void devtoolsLikeDefaultsAreLowestAndRepositorySettingsWin() {
        assertThat(environment.getPropertySources().contains("devtools")).isTrue();
        assertThat(environment.getProperty("spring.mvc.log-resolved-exception", Boolean.class)).isFalse();
        assertThat(environment.getProperty("spring.web.error.include-stacktrace")).isEqualTo("never");
    }

    @Test
    void signupValidationFailureDoesNotLogTheRejectedPassword(CapturedOutput output) {
        Res res = postJson("/api/v1/auth/signup", json("email", "f2-log@example.com", "password", CANARY_PASSWORD));

        assertThat(res.status()).isEqualTo(400);
        JsonNode body = res.json();
        assertThat(body.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(body.get("traceId").asString()).isEqualTo(res.header("X-Request-Id")).isNotBlank();
        assertThat(body.get("errors").get(0).get("field").asString()).isEqualTo("password");
        assertThat(res.body()).doesNotContain(CANARY_PASSWORD);
        assertThat(output.getAll()).doesNotContain(CANARY_PASSWORD).doesNotContain("rejected value");
    }

    @Test
    void invalidBearerTokenIsNotLogged(CapturedOutput output) {
        Res res = get("/api/v1/me", "Authorization", bearer(CANARY_TOKEN));

        assertThat(res.status()).isEqualTo(401);
        assertThat(res.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(res.body()).doesNotContain(CANARY_TOKEN);
        assertThat(output.getAll()).doesNotContain(CANARY_TOKEN).doesNotContain("F2CanaryPayload");
    }

    @Test
    void manualTransactionInputErrorsDoNotLogTheRequestValues(CapturedOutput output) {
        String token = signupVerifiedAndLogin("f2-tx@example.com", "Passw0rd!demo");
        // 검증 실패(카테고리 없음 + 설명 canary) → MethodArgumentNotValidException
        Res invalid = postJson("/api/v1/me/transactions",
                json("transactedOn", "2026-11-03", "description", CANARY_DESCRIPTION, "amount", 8000, "txType", "EXPENSE",
                        "category", "NoSuchCategory-" + CANARY_DESCRIPTION, "accountName", "Cash"),
                "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString());
        // 본문 읽기 실패(금액 자리에 문자열 canary) → HttpMessageNotReadableException
        Res unreadable = postJson("/api/v1/me/transactions",
                "{\"transactedOn\":\"2026-11-03\",\"description\":\"" + CANARY_DESCRIPTION + "\",\"amount\":\"" + CANARY_AMOUNT
                        + "\",\"txType\":\"EXPENSE\",\"category\":\"Restaurants\"}",
                "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString());

        assertThat(invalid.status()).isEqualTo(400);
        assertThat(unreadable.status()).isEqualTo(400);
        assertThat(invalid.json().get("traceId").asString()).isNotBlank();
        assertThat(unreadable.json().get("errors").get(0).get("field").asString()).isEqualTo("amount");
        assertThat(output.getAll()).doesNotContain(CANARY_DESCRIPTION).doesNotContain(CANARY_AMOUNT)
                .doesNotContain("Resolved [");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();
    }

    @Test
    void defaultErrorResponseHasNoStackTraceOrExceptionDetails() {
        Res res = get("/error", "Accept", "application/json");

        assertThat(res.body()).doesNotContain("\"trace\"").doesNotContain("\"exception\"").doesNotContain("\"errors\"")
                .doesNotContain("at org.springframework");
    }
}
