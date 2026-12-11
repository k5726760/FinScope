package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * PX X4 비밀번호 재설정 요청 제한 연결 (SPEC §10.3): 요청 전체 120/1시간·IP 5/1시간·계정 발급 3/최근 1시간(DB, 초과도 202),
 * 확인 전체 120/1분·토큰 확인 IP 10/15분(X5 인증 확인과 같은 버킷). 시각은 창 시작에 맞춘 {@link MutableClock}이고, 테스트 사이 제한 상태는
 * 기반 클래스가 비운다. 한 테스트 안의 한도는 실제 수치 그대로이며 요청마다 초기화하지 않는다.
 * <ul>
 *   <li>검사 순서: 전체 → IP(본문을 읽기 전, 형식 오류도 셈) → 형식 → 업무 처리. 전체 한도에서 거부되면 IP를 세지 않는다</li>
 *   <li>429·{@code Retry-After}(창 끝까지 남은 초), 다음 창 허용, 위조 {@code X-Forwarded-For} 무시(키는 접속 주소만)</li>
 *   <li>계정 한도는 사용·폐기된 발급 이력도 세고, 정확히 1시간 전 발급은 세지 않는다. 한도 초과는 202이고 기존 토큰을 바꾸지 않는다</li>
 *   <li>여러 IP에서 오는 전체 한도는 같은 컨텍스트의 MockMvc로 요청마다 테스트용 사설 주소를 지정해 확인한다(X2 로그인과 같은 방식)</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
@AutoConfigureMockMvc
class PasswordResetRateLimitIntegrationTest extends HttpApiTest {

    private static final Instant WINDOW = Instant.parse("2026-12-10T08:00:00Z");   // 1분·15분·1시간 창의 시작
    private static final String REQUEST = "/api/v1/auth/password-reset/request";
    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String PASSWORD = "Passw0rd!x4rl";
    private static final String NEW = "N3w-Passw0rd!rl";
    /** 테스트 HTTP 클라이언트의 루프백 IP 키 ({@code LoginRateLimitIntegrationTest}에서 확인한 값) */
    private static final String LOOPBACK_KEY = "127.0.0.1";
    private static final Pattern LINK_TOKEN = Pattern.compile("#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;
    @Autowired private MockMvc mockMvc;

    @BeforeEach
    void alignClock() {
        clock.set(WINDOW);
    }

    /** X5: 회원가입의 이메일 인증 메일이 도착할 때까지 기다려 확인하고 캡처를 비운다(아래 메일 건수는 재설정 메일만 센다) */
    private long signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private Res request(String email, String... headers) {
        return postJson(REQUEST, json("email", email), headers);
    }

    private Res confirm(String token, String newPassword) {
        return postJson(CONFIRM, json("token", token, "newPassword", newPassword));
    }

    private int count(RateLimitPolicy policy, String key) {
        return RateLimiterTestAccess.currentCount(rateLimiter, policy, key);
    }

    /** 사용자의 재설정 토큰 (X5: 회원가입의 이메일 인증 토큰과 섞이지 않게 목적을 명시한다) */
    private List<Map<String, Object>> tokens(long userId) {
        return jdbcTemplate.queryForList("SELECT id, created_at, used_at, revoked_at FROM account_tokens WHERE user_id = ? "
                        + "AND purpose = 'PASSWORD_RESET' ORDER BY id",
                userId);
    }

    private long insertToken(long userId, String raw, Instant created, Instant used, Instant revoked) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, AccountTokenCodec.hash(raw), Timestamp.from(created), Timestamp.from(created.plusSeconds(900)),
                used == null ? null : Timestamp.from(used), revoked == null ? null : Timestamp.from(revoked));
    }

    private MockHttpServletResponse from(String remoteAddr, String path, String body) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                        .with(r -> {
                            r.setRemoteAddr(remoteAddr);
                            return r;
                        }))
                .andReturn().getResponse();
    }

    private static void assertTooMany(Res r, String retryAfter) {
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(r.json().has("errors")).isFalse();
    }

    private static void assertMockTooMany(MockHttpServletResponse r, String retryAfter) throws Exception {
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)).get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.getHeader("Retry-After")).isEqualTo(retryAfter);
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    // ------------------------------------------------------------------ 재설정 요청: IP·전체

    @Test
    void theSixthRequestFromOneIpInAnHourIs429EvenForAnExistingAccountAndForgedForwardedForIsIgnored() throws Exception {
        long id = signup("x4-rl-ip@example.com");
        for (int i = 1; i <= 5; i++) {
            Res r = request("x4-rl-nobody" + i + "@example.com", "X-Forwarded-For", "203.0.113." + i);
            assertThat(r.status()).as("request %d", i).isEqualTo(202);
        }
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP, LOOPBACK_KEY)).isEqualTo(5);
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).as("위조 주소로 키를 만들지 않는다").isEqualTo(1);

        assertTooMany(request("x4-rl-ip@example.com", "X-Forwarded-For", "198.51.100.7"), "3600");
        assertThat(tokens(id)).isEmpty();                                    // 거부된 요청은 업무 처리까지 가지 않는다
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP, LOOPBACK_KEY)).isEqualTo(5);

        clock.set(WINDOW.plus(Duration.ofMinutes(59)));
        assertTooMany(request("x4-rl-ip@example.com"), "60");

        clock.set(WINDOW.plus(Duration.ofHours(1)));                         // 다음 1시간 창
        capturedMail.expect(1);
        assertThat(request("x4-rl-ip@example.com").status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokens(id)).hasSize(1);
    }

    @Test
    void invalidBodiesCountTowardsTheIpLimitAndTheIpLimitIsCheckedBeforeTheBodyIsRead() {
        for (int i = 0; i < 5; i++) {
            assertThat(postJson(REQUEST, json("email", "not-an-email")).status()).isEqualTo(400);
        }
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL, null)).isEqualTo(5);
        assertTooMany(postJson(REQUEST, "{broken json"), "3600");           // 형식보다 IP 한도가 먼저
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL, null)).isEqualTo(6);   // 전체는 IP보다 먼저 센다
    }

    @Test
    void theTotalOf120PerHourAppliesAcrossIpsBeforeTheIpLimit() throws Exception {
        long id = signup("x4-rl-total@example.com");
        String body = json("email", "x4-rl-nobody@example.com");
        for (int ip = 1; ip <= 24; ip++) {                                   // 24 IP × 5 = 120, 어느 IP도 6번째를 보내지 않는다
            for (int i = 0; i < 5; i++) {
                assertThat(from("10.0.4." + ip, REQUEST, body).getStatus()).isEqualTo(202);
            }
        }
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL, null)).isEqualTo(120);

        assertMockTooMany(from("10.0.5.1", REQUEST, json("email", "x4-rl-total@example.com")), "3600");
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP, "10.0.5.1")).as("전체 한도에서 멈추면 IP를 세지 않는다").isZero();
        assertThat(tokens(id)).isEmpty();

        // 같은 창에서 이전 버킷을 채운 상태로 형식 오류 본문도 전체 한도가 먼저다
        assertMockTooMany(from("10.0.5.2", REQUEST, "{broken json"), "3600");

        clock.set(WINDOW.plus(Duration.ofHours(1)));
        capturedMail.expect(1);
        assertThat(from("10.0.5.1", REQUEST, json("email", "x4-rl-total@example.com")).getStatus()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokens(id)).hasSize(1);
    }

    // ------------------------------------------------------------------ 재설정 요청: 계정 발급 한도 (DB)

    @Test
    void theAccountLimitCountsUsedAndRevokedTokensAndExceedingItIs202WithoutChangingTheActiveToken() throws Exception {
        long id = signup("x4-rl-account@example.com");
        insertToken(id, CODEC.newRawToken(), WINDOW.minus(Duration.ofMinutes(50)), WINDOW.minus(Duration.ofMinutes(45)), null);   // 사용
        insertToken(id, CODEC.newRawToken(), WINDOW.minus(Duration.ofMinutes(40)), null, WINDOW.minus(Duration.ofMinutes(35)));   // 폐기
        capturedMail.expect(1);

        Res third = request("x4-rl-account@example.com");                   // 이력 2건 → 3번째 발급
        assertThat(third.status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        String active = tokenFrom(capturedMail.sent().getFirst());
        List<Map<String, Object>> afterThird = tokens(id);
        assertThat(afterThird).hasSize(3);

        Res fourth = request("x4-rl-account@example.com");                  // 한도 초과
        assertThat(fourth.status()).isEqualTo(202);
        assertThat(fourth.body()).isEqualTo(third.body());
        assertThat(fourth.header("Retry-After")).isNull();
        assertThat(tokens(id)).isEqualTo(afterThird);                        // 발급·폐기 없음
        assertThat(capturedMail.sent()).hasSize(1);
        assertThat(confirm(active, NEW).status()).isEqualTo(204);           // 기존 유효 토큰은 그대로 쓸 수 있다
    }

    @Test
    void aTokenIssuedExactlyOneHourAgoIsNotCounted() throws Exception {
        long id = signup("x4-rl-boundary@example.com");
        capturedMail.expect(3);
        for (int i = 0; i < 3; i++) {
            assertThat(request("x4-rl-boundary@example.com").status()).isEqualTo(202);
        }
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        List<Map<String, Object>> issued = tokens(id);
        assertThat(issued).hasSize(3);
        assertThat(issued).allSatisfy(t -> assertThat(((Timestamp) t.get("created_at")).toInstant()).isEqualTo(WINDOW));

        clock.set(WINDOW.plus(Duration.ofHours(1)).minusNanos(1_000));       // 1시간 - 1마이크로초: 3건 모두 셈
        assertThat(request("x4-rl-boundary@example.com").status()).isEqualTo(202);
        assertThat(tokens(id)).isEqualTo(issued);

        clock.set(WINDOW.plus(Duration.ofHours(1)));                         // 정확히 1시간: created_at > now - 1h 아님 → 0건
        capturedMail.expect(1);
        assertThat(request("x4-rl-boundary@example.com").status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        List<Map<String, Object>> after = tokens(id);
        assertThat(after).hasSize(4);
        assertThat(after.get(2).get("revoked_at")).isNotNull();             // 이전 활성 토큰은 재발급으로 폐기
        assertThat(after.get(3).get("revoked_at")).isNull();
    }

    // ------------------------------------------------------------------ 재설정 확인

    @Test
    void theEleventhConfirmFromOneIpInFifteenMinutesIs429EvenWithAValidToken() {
        long id = signup("x4-rl-confirm@example.com");
        String raw = CODEC.newRawToken();
        long tokenId = insertToken(id, raw, WINDOW.minusSeconds(60), null, null);
        for (int i = 1; i <= 10; i++) {
            Res r = confirm(CODEC.newRawToken(), NEW);                       // 실패(INVALID_TOKEN)도 IP 한도에 센다
            assertThat(r.status()).as("confirm %d", i).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
        }
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(10);

        assertTooMany(confirm(raw, NEW), "900");
        assertThat(jdbcTemplate.queryForObject("SELECT used_at FROM account_tokens WHERE id = ?", Timestamp.class, tokenId)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, id)).isZero();

        clock.set(WINDOW.plus(Duration.ofMinutes(14)));
        assertTooMany(confirm(raw, NEW), "60");
        clock.set(WINDOW.plus(Duration.ofMinutes(15)).minusSeconds(1));     // 같은 15분 창의 마지막 초
        assertTooMany(confirm(raw, NEW), "1");
    }

    @Test
    void confirmFormatErrorsCountTowardsTheIpLimitAndTheLimitIsCheckedBeforeTheBody() {
        for (int i = 0; i < 10; i++) {
            assertThat(postJson(CONFIRM, json("token", "", "newPassword", NEW)).status()).isEqualTo(400);
        }
        assertTooMany(postJson(CONFIRM, "{broken json"), "900");
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isEqualTo(11);
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, LOOPBACK_KEY)).isEqualTo(10);

        clock.set(WINDOW.plus(Duration.ofMinutes(15)));                      // 다음 15분 창
        assertThat(postJson(CONFIRM, json("token", "", "newPassword", NEW)).status()).isEqualTo(400);
    }

    @Test
    void theConfirmTotalOf120PerMinuteAppliesAcrossIps() throws Exception {
        String body = json("token", CODEC.newRawToken(), "newPassword", NEW);
        for (int ip = 1; ip <= 12; ip++) {                                   // 12 IP × 10 = 120
            for (int i = 0; i < 10; i++) {
                assertThat(from("10.0.6." + ip, CONFIRM, body).getStatus()).isEqualTo(400);
            }
        }
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isEqualTo(120);
        assertMockTooMany(from("10.0.7.1", CONFIRM, body), "60");
        assertThat(count(RateLimitPolicy.TOKEN_CONFIRM_IP, "10.0.7.1")).isZero();

        clock.set(WINDOW.plusSeconds(60));
        assertThat(from("10.0.7.1", CONFIRM, body).getStatus()).isEqualTo(400);
    }

    // ------------------------------------------------------------------ 인증 헤더가 잘못된 요청

    @Test
    void anInvalidBearerHeaderIsRejectedBeforeTheLimitersAndIsNotCounted() {
        Res r = request("x4-rl-bearer@example.com", "Authorization", "Bearer not-a-jwt");
        Res c = postJson(CONFIRM, json("token", CODEC.newRawToken(), "newPassword", NEW), "Authorization", "Bearer not-a-jwt");
        assertThat(r.status()).isEqualTo(401);
        assertThat(c.status()).isEqualTo(401);
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL, null)).isZero();
        assertThat(count(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, null)).isZero();
    }
}
