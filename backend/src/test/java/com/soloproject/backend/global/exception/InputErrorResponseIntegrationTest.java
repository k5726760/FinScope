package com.soloproject.backend.global.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.soloproject.backend.support.HttpApiTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * WU-A 오류 응답 HTTP 계약 (2026-12-03 P6-7d 개선). 실제 Spring MVC·Jackson 설정·필터로 최상위 문구, errors[].message,
 * 기존 code·reason·상태, traceId = X-Request-Id, 헤더 오류 문구 유지, 내부 정보 미노출을 확인한다.
 * <p><b>테스트 DB를 쓴다</b>(각 테스트 전 TRUNCATE). P6-7d 수동 검증 데이터 보존 기간에는 실행하지 않는다(2026-12-03 작성, 미실행).
 */
class InputErrorResponseIntegrationTest extends HttpApiTest {

    private static final String PROFILE = "/api/v1/me/financial-profile";
    private String token;

    /**
     * 사용자에게 보이는 문구만 모은다: 최상위 message와 errors[].message(필드별 message가 없는 오류는 건너뛴다, API §1.5).
     * 응답 본문 전체에는 무작위 UUID traceId가 있어 숫자 부분 문자열("72") 부정 단언이 우연히 실패할 수 있다(2026-12-03 간헐 실패).
     */
    private static java.util.List<String> userMessages(Res r) {
        java.util.List<String> messages = new java.util.ArrayList<>();
        messages.add(r.json().get("message").asString());
        JsonNode errors = r.json().get("errors");
        if (errors != null) {
            errors.forEach(e -> {
                if (e.has("message")) {
                    messages.add(e.get("message").asString());
                }
            });
        }
        return messages;
    }

    @BeforeEach
    void login() {
        token = signupVerifiedAndLogin("wua@example.com", "Passw0rd!demo");
    }

    private static void assertNoLeak(Res r) {
        assertThat(r.body()).doesNotContain("Exception", "jackson", "java.", "at com.", "Long", "\"kind\"");
        assertThat(r.json().get("traceId").asString()).isEqualTo(r.header("X-Request-Id"));
    }

    @Test
    void profileDecimalAmountNamesTheFieldAndKeepsStatusAndCode() {
        Res r = putJson(PROFILE, "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\","
                + "\"payAmount\":3200000.5,\"payday\":25}", "Authorization", bearer(token));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(r.json().get("message").asString()).isEqualTo("입력 형식이 올바르지 않습니다.");
        JsonNode e = r.json().get("errors").get(0);
        assertThat(e.get("field").asString()).isEqualTo("payAmount");
        assertThat(e.get("reason").asString()).isEqualTo("must be an integer between 0 and 999999999999");
        assertThat(e.get("message").asString()).isEqualTo("회당 급여 금액은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");
        assertThat(r.body()).doesNotContain("3200000.5");
        assertNoLeak(r);
    }

    @Test
    void profileRangeErrorMatchesTheApprovedExample() {
        Res r = putJson(PROFILE, "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"MONTHLY\","
                + "\"payAmount\":1000000000000,\"payday\":25}", "Authorization", bearer(token));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("message").asString()).isEqualTo("입력값이 허용 범위를 벗어났습니다.");
        JsonNode e = r.json().get("errors").get(0);
        assertThat(e.get("reason").asString()).isEqualTo("must be less than or equal to 999999999999");
        assertThat(e.get("message").asString()).isEqualTo("회당 급여 금액은 0원 이상 999,999,999,999원 이하로 입력해 주세요.");
        assertNoLeak(r);
    }

    @Test
    void realSyntaxErrorKeepsTheOldResponse() {
        Res r = putJson(PROFILE, "{\"currentBalance\":", "Authorization", bearer(token));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("message").asString()).isEqualTo("요청 본문을 읽을 수 없습니다.");
        assertThat(r.json().has("errors")).isFalse();
        assertNoLeak(r);
    }

    @Test
    void signupPasswordGetsTheDetailedPolicyButLoginDoesNot() {
        Res signup = postJson("/api/v1/auth/signup", signupJson("short@example.com", "short1"), "X-Request-Id", "trace-72-short");
        assertThat(signup.status()).isEqualTo(400);
        JsonNode e = signup.json().get("errors").get(0);
        assertThat(e.get("field").asString()).isEqualTo("password");
        assertThat(e.get("reason").asString()).isEqualTo("must be at least 8 characters");
        assertThat(e.get("message").asString()).isEqualTo("비밀번호는 8자 이상으로 입력해 주세요.");
        assertThat(signup.json().get("traceId").asString()).isEqualTo("trace-72-short").contains("72");
        assertThat(userMessages(signup)).hasSize(2).allSatisfy(m -> assertThat(m).doesNotContain("72", "바이트"));
        assertThat(signup.body()).doesNotContain("바이트");   // 한국어 안내는 traceId와 겹칠 수 없어 응답 전체로도 확인
        assertThat(signup.body()).doesNotContain("short1");

        Res login = postJson("/api/v1/auth/login", "{\"email\":\"wua@example.com\"}", "X-Request-Id", "trace-72-login");
        assertThat(login.status()).isEqualTo(400);
        assertThat(login.json().get("message").asString()).isEqualTo("필수 입력값이 누락되었습니다. 다시 입력해 주세요.");
        assertThat(login.json().get("errors").get(0).get("message").asString()).isEqualTo("비밀번호를 입력해 주세요.");
        assertThat(login.json().get("traceId").asString()).isEqualTo("trace-72-login").contains("72");
        assertThat(userMessages(login)).hasSize(2).allSatisfy(m -> assertThat(m).doesNotContain("8자", "72", "바이트"));
        assertThat(login.body()).doesNotContain("8자", "바이트");

        // 기존 인증 실패 정책 유지: 비밀번호 불일치와 없는 계정이 같은 응답
        Res wrong = postJson("/api/v1/auth/login", signupJson("wua@example.com", "wrong-password"));
        Res unknown = postJson("/api/v1/auth/login", signupJson("nobody@example.com", "wrong-password"));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.json().get("code").asString()).isEqualTo(unknown.json().get("code").asString());
        assertThat(wrong.json().get("message").asString()).isEqualTo(unknown.json().get("message").asString());
        assertThat(wrong.json().has("errors")).isFalse();
    }

    /**
     * 헤더 오류는 기존 문구 유지(D1-b). 본문 검증(@Valid)이 헤더 검사보다 먼저이므로(HEAD부터 같은 순서) 본문은 정상 요청 계약을 만족하게
     * 보내고 Idempotency-Key만 뺀다. 2026-12-03 첫 실행에서 본문 {}를 함께 보내 본문 필수값 오류가 먼저 나온 테스트 입력 오류를 고쳤다.
     */
    @Test
    void missingIdempotencyKeyWithAValidBodyKeepsTheApprovedHeaderMessage() {
        String validBody = "{\"transactedOn\":\"2019-09-28\",\"description\":\"전통시장 현금\",\"amount\":1,"
                + "\"txType\":\"EXPENSE\",\"category\":\"Groceries\",\"accountName\":\"Cash\"}";
        Res r = postJson("/api/v1/me/transactions", validBody, "Authorization", bearer(token),
                "X-Request-Id", "trace-wua-header");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(r.json().get("message").asString()).isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(r.json().get("errors")).hasSize(1);
        JsonNode e = r.json().get("errors").get(0);
        assertThat(e.get("field").asString()).isEqualTo("Idempotency-Key");
        assertThat(e.get("reason").asString()).isEqualTo("required header is missing");
        assertThat(e.has("message")).isFalse();   // 헤더 오류는 errors[].message 없음 (D1-b)
        assertThat(r.json().get("traceId").asString()).isEqualTo("trace-wua-header");
        assertNoLeak(r);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();
    }

    @Test
    void unreadOnlyFilterIsAnUnsupportedValueWithTheExistingReason() {
        Res docs = get("/api/v1/me/alerts?unreadOnly=abc", "Authorization", bearer(token));
        assertThat(docs.status()).isEqualTo(400);
        assertThat(docs.json().get("message").asString()).isEqualTo("지원하지 않는 입력값입니다.");
        assertThat(docs.json().get("errors").get(0).get("reason").asString()).isEqualTo("must be true or false");
    }
}
