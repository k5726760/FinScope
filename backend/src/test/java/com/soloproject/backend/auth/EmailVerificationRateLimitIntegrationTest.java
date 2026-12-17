package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * PX X5 이메일 인증 요청 제한 연결 (SPEC §10.3, 2026-12-11 결정 3): 재요청 전체 60/1분, 확인 전체 120/1분, 토큰 확인 IP 10/15분은 X4 재설정
 * 확인과 <b>같은 버킷</b>(새 IP 버킷 없음). 시각은 창 시작에 맞춘 {@link MutableClock}이고 테스트 사이 제한 상태는 기반 클래스가 비운다.
 * <ul>
 *   <li>전체 한도 429·{@code Retry-After}(창 끝까지 남은 초)·다음 창 허용. 재요청 전체 한도는 인증 뒤 업무 처리 전에 센다(204도 셈)</li>
 *   <li>X4 확인 5회 + X5 확인 5회 뒤 11번째는 어느 쪽이든 429 (두 순서)</li>
 *   <li>확인은 형식 오류도 IP 한도에 세고, 한도 검사는 본문을 읽기 전이다. 거부된 확인은 토큰을 소비하지 않는다</li>
 *   <li>잘못된 Bearer 헤더는 제한기보다 먼저 401이고 세지 않는다</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
@AutoConfigureMockMvc
class EmailVerificationRateLimitIntegrationTest extends HttpApiTest {

    private static final Instant WINDOW = Instant.parse("2026-12-11T08:00:00Z");   // 1분·15분 창의 시작
    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String CONFIRM = "/api/v1/auth/email-verification/confirm";
    private static final String RESET_CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String PASSWORD = "Passw0rd!x5rl";
    private static final String LOOPBACK_KEY = "127.0.0.1";
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;
    @Autowired private MockMvc mockMvc;

    @BeforeEach
    void alignClock() {
        clock.set(WINDOW);
    }

    private long signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private String login(String email) {
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    private int count(RateLimitPolicy policy, String key) {
        return RateLimiterTestAccess.currentCount(rateLimiter, policy, key);
    }

    private Res x5Confirm(String raw) {
        return postJson(CONFIRM, json("token", raw));
    }

    private Res x4Confirm(String raw) {
        return postJson(RESET_CONFIRM, json("token", raw, "newPassword", "N3w-Passw0rd!rl"));
    }

    private MockHttpServletResponse from(String remoteAddr, String path, String body) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                        .with(r -> {
                            r.setRemoteAddr(remoteAddr);
                            return r;
                        }))
                .andReturn().getResponse();
    }

    private static final String COMMON_MESSAGE = "시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.";

    /** 전체·IP 요청 제한 429: 공통 문구 그대로(X5 사용자별 발급 한도 문구를 쓰지 않는다) */
    private static void assertTooMany(Res r, String retryAfter) {
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(r.json().get("message").asString()).isEqualTo(COMMON_MESSAGE);
        assertThat(r.json().has("errors")).isFalse();
    }

    private static void assertMockTooMany(MockHttpServletResponse r, String retryAfter) throws Exception {
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)).get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.getHeader("Retry-After")).isEqualTo(retryAfter);
        assertThat(JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)).get("message").asString()).isEqualTo(COMMON_MESSAGE);
    }

    // ------------------------------------------------------------------ 재요청 전체

    @Test
    void theSixtyFirstResendInAMinuteIs429AcrossUsersAndTheNextWindowIsAllowed() throws Exception {
        signup("x5-rl-total@example.com");
        jdbcTemplate.update("UPDATE users SET email_verified_at = ? WHERE email = ?", Timestamp.from(WINDOW), "x5-rl-total@example.com");
        String jwt = login("x5-rl-total@example.com");
        for (int i = 1; i <= 60; i++) {
            Res r = postJson(REQUEST, "", "Authorization", bearer(jwt));
            assertThat(r.status()).as("request %d", i).isEqualTo(204);         // 이미 인증(204)도 전체 한도에 센다
        }
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL, null)).isEqualTo(60);

        assertTooMany(postJson(REQUEST, "", "Authorization", bearer(jwt)), "60");
        clock.set(WINDOW.plusSeconds(59));
        assertTooMany(postJson(REQUEST, "", "Authorization", bearer(jwt)), "1");
        clock.set(WINDOW.plusSeconds(60));
        assertThat(postJson(REQUEST, "", "Authorization", bearer(jwt)).status()).isEqualTo(204);
    }

    @Test
    void theUserIssueLimitUsesItsOwnGuidanceWhileTheEndpointTotalKeepsTheCommonMessage() throws Exception {
        signup("x5-rl-message@example.com");
        String jwt = login("x5-rl-message@example.com");
        Res user = postJson(REQUEST, "", "Authorization", bearer(jwt));      // 회원가입 직후: 60초 간격 제한(사용자별 DB 한도)
        assertThat(user.status()).isEqualTo(429);
        assertThat(user.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(user.json().get("message").asString()).isEqualTo("1분 후 다시 요청해 주세요.");
        assertThat(user.header("Retry-After")).isEqualTo("60");
        for (int i = 2; i <= 60; i++) {
            assertThat(postJson(REQUEST, "", "Authorization", bearer(jwt)).status()).as("request %d", i).isEqualTo(429);
        }
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL, null)).isEqualTo(60);
        assertTooMany(postJson(REQUEST, "", "Authorization", bearer(jwt)), "60");   // 전체 한도: 공통 문구
    }

    @Test
    void anUnauthenticatedResendIsRejectedBeforeTheLimiterAndIsNotCounted() throws Exception {
        assertThat(postJson(REQUEST, "").status()).isEqualTo(401);
        assertThat(postJson(REQUEST, "", "Authorization", "Bearer not-a-jwt").status()).isEqualTo(401);
        assertThat(postJson(CONFIRM, json("token", CODEC.newRawToken()), "Authorization", "Bearer not-a-jwt").status())
                .isEqualTo(401);
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL, null)).isZero();
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL, null)).isZero();
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isZero();
    }

    // ------------------------------------------------------------------ 확인: IP (X4와 같은 버킷)

    @Test
    void fiveX4ConfirmsThenFiveX5ConfirmsMakeTheEleventhX5Confirm429() throws Exception {
        long id = signup("x5-rl-shared-a@example.com");
        long tokenId = jdbcTemplate.queryForObject(
                "SELECT id FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION'", Long.class, id);
        for (int i = 1; i <= 5; i++) {
            assertThat(x4Confirm(CODEC.newRawToken()).status()).as("x4 %d", i).isEqualTo(400);
        }
        for (int i = 1; i <= 5; i++) {
            assertThat(x5Confirm(CODEC.newRawToken()).status()).as("x5 %d", i).isEqualTo(400);
        }
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(10);

        assertTooMany(x5Confirm(CODEC.newRawToken()), "900");
        assertTooMany(x4Confirm(CODEC.newRawToken()), "900");
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isEqualTo(6);
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL, null)).isEqualTo(6);
        assertThat(jdbcTemplate.queryForObject("SELECT used_at FROM account_tokens WHERE id = ?", Timestamp.class, tokenId)).isNull();

        clock.set(WINDOW.plus(Duration.ofMinutes(15)));                      // 다음 15분 창
        assertThat(x5Confirm(CODEC.newRawToken()).status()).isEqualTo(400);
    }

    @Test
    void fiveX5ConfirmsThenFiveX4ConfirmsMakeTheEleventhX4Confirm429() throws Exception {
        for (int i = 1; i <= 5; i++) {
            assertThat(x5Confirm(CODEC.newRawToken()).status()).as("x5 %d", i).isEqualTo(400);
        }
        for (int i = 1; i <= 5; i++) {
            assertThat(x4Confirm(CODEC.newRawToken()).status()).as("x4 %d", i).isEqualTo(400);
        }
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(10);
        assertTooMany(x4Confirm(CODEC.newRawToken()), "900");
        assertTooMany(x5Confirm(CODEC.newRawToken()), "900");
    }

    @Test
    void aValidTokenIsNotConsumedOnceTheIpLimitIsReached() throws Exception {
        long id = signup("x5-rl-valid@example.com");
        long tokenId = jdbcTemplate.queryForObject(
                "SELECT id FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION'", Long.class, id);
        String raw = CODEC.newRawToken();
        jdbcTemplate.update("UPDATE account_tokens SET token_hash = ? WHERE id = ?", AccountTokenCodec.hash(raw), tokenId);
        for (int i = 0; i < 10; i++) {
            assertThat(x5Confirm(CODEC.newRawToken()).status()).isEqualTo(400);
        }
        assertTooMany(x5Confirm(raw), "900");
        assertThat(jdbcTemplate.queryForObject("SELECT used_at FROM account_tokens WHERE id = ?", Timestamp.class, tokenId)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at FROM users WHERE id = ?", Timestamp.class, id)).isNull();

        clock.set(WINDOW.plus(Duration.ofMinutes(14)));
        assertTooMany(x5Confirm(raw), "60");
        clock.set(WINDOW.plus(Duration.ofMinutes(15)));
        assertThat(x5Confirm(raw).status()).isEqualTo(204);
    }

    @Test
    void confirmFormatErrorsCountTowardTheIpLimitAndTheLimitIsCheckedBeforeTheBody() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(postJson(CONFIRM, json("token", "")).status()).isEqualTo(400);
        }
        assertTooMany(postJson(CONFIRM, "{broken json"), "900");
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL, null)).isEqualTo(11);
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(10);
    }

    // ------------------------------------------------------------------ 확인: 전체

    @Test
    void theConfirmTotalOf120PerMinuteAppliesAcrossIps() throws Exception {
        String body = json("token", CODEC.newRawToken());
        for (int ip = 1; ip <= 12; ip++) {                                   // 12 IP × 10 = 120
            for (int i = 0; i < 10; i++) {
                assertThat(from("10.0.16." + ip, CONFIRM, body).getStatus()).isEqualTo(400);
            }
        }
        assertThat(count(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL, null)).isEqualTo(120);
        assertMockTooMany(from("10.0.17.1", CONFIRM, body), "60");
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, "10.0.17.1")).isZero();   // 전체에서 거부되면 IP를 세지 않음
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isZero();   // 전체 한도는 엔드포인트별

        clock.set(WINDOW.plusSeconds(60));
        assertThat(from("10.0.17.1", CONFIRM, body).getStatus()).isEqualTo(400);
    }
}
