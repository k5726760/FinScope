package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PX X4, API §9.2, SPEC §10.2·§10.3·§10.4 R11, AGENTS §9.5 토큰·메일): {@code POST /api/v1/auth/password-reset/request}.
 * <ul>
 *   <li>인증 없이 202. 계정 있음·없음·계정 한도 초과의 상태·본문·헤더(이름·값, 변하는 값 제외)가 같다</li>
 *   <li>있는 계정만 토큰 1건(해시만 저장, 원문 미저장)과 FinScope 재설정 메일 1통(커밋 후, 저장된 주소로). 재발급하면 이전 토큰 폐기</li>
 *   <li>링크는 설정 기준 주소 + {@code /password-reset#token=}이며 Forwarded·X-Forwarded-Host·X-Forwarded-Proto·Origin 헤더를 쓰지 않는다
 *       (Host 헤더는 JDK HTTP 클라이언트가 바꿀 수 없어 이 테스트 밖: 링크는 설정 값으로만 만든다는 것을 단위 테스트가 확인)</li>
 *   <li>이메일 대소문자 무시 조회(로그인과 같음), 관리자 계정도 같은 정책, 형식 오류·알 수 없는 필드 400(아무것도 쓰지 않음)</li>
 *   <li>발급 중 DB 오류는 500 INTERNAL_ERROR이고 202로 숨기지 않는다(토큰·메일 없음)</li>
 * </ul>
 * 메일은 테스트 캡처 구현으로만 받는다(실제 SMTP 없음). 한 테스트의 재설정 요청은 같은 IP 한도(1시간 5회) 안이다.
 */
class PasswordResetRequestIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/auth/password-reset/request";
    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String ACCEPTED_MESSAGE = "입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.";
    private static final String PASSWORD = "Passw0rd!x4req";
    private static final Pattern LINK_TOKEN = Pattern.compile("#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    /** 요청마다 달라도 되는 응답 헤더 (나머지 헤더는 이름·값이 같아야 한다) */
    private static final Set<String> VOLATILE_HEADERS = Set.of("date", "x-request-id", ":status");

    @MockitoSpyBean
    private AccountTokenRepository accountTokenRepository;

    private AccountTokenRepository spy() {
        return AopTestUtils.getUltimateTargetObject(accountTokenRepository);
    }

    @BeforeEach
    void resetSpy() {
        reset(spy());
    }

    @AfterEach
    void resetSpyAfter() {
        reset(spy());
    }

    private Res request(String email, String... headers) {
        return postJson(PATH, json("email", email), headers);
    }

    /**
     * X5부터 회원가입은 이메일 인증 토큰 1건과 인증 메일 1통을 만든다. 그 메일이 도착할 때까지 기다려 확인한 뒤 캡처를 비우므로, 아래 메일 건수
     * 검증은 재설정 메일만 센다(X5 비동기 메일 격리, {@link EmailVerificationSignupIntegrationTest#awaitSignupMailThenClear}).
     */
    private long signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE lower(email) = lower(?)", Long.class, email);
    }

    /** 재설정 토큰 수 (X5: 회원가입의 이메일 인증 토큰은 {@link #verificationTokens}로 따로 확인한다) */
    private int tokenCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE purpose = 'PASSWORD_RESET'", Integer.class);
    }

    /** 사용자의 재설정 토큰 (X5: 목적을 명시한다) */
    private List<Map<String, Object>> tokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, purpose, token_hash, created_at, expires_at, used_at, revoked_at
                FROM account_tokens WHERE user_id = ? AND purpose = 'PASSWORD_RESET' ORDER BY id
                """, userId);
    }

    /** 사용자의 이메일 인증 토큰 (X5: 회원가입 때 1건. 재설정 요청은 이 토큰을 바꾸지 않는다) */
    private List<Map<String, Object>> verificationTokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, used_at, revoked_at FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION' ORDER BY id
                """, userId);
    }

    private long insertToken(long userId, String hashChar, Instant created, Instant used, Instant revoked) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, hashChar.repeat(64), Timestamp.from(created), Timestamp.from(created.plusSeconds(900)),
                used == null ? null : Timestamp.from(used), revoked == null ? null : Timestamp.from(revoked));
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).as("reset link in body").isTrue();
        return m.group(1);
    }

    private static Map<String, String> stableHeaders(Res r) {
        Map<String, String> h = new java.util.TreeMap<>(r.headers());
        h.keySet().removeIf(VOLATILE_HEADERS::contains);
        return h;
    }

    private static void assertAccepted(Res r) {
        assertThat(r.status()).isEqualTo(202);
        assertThat(r.json().size()).isEqualTo(1);
        assertThat(r.json().get("message").asString()).isEqualTo(ACCEPTED_MESSAGE);
        assertThat(r.header("Retry-After")).isNull();
        assertThat(r.header("Location")).isNull();
    }

    // ------------------------------------------------------------------ 같은 202

    @Test
    void existingUnknownAndAccountLimitedEmailsGetTheSameStatusBodyAndHeaders() throws Exception {
        long existing = signup("x4-exists@example.com");
        long limited = signup("x4-limited@example.com");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        // 최근 1시간 발급 3건 → 계정 한도. V8 uq_account_tokens_active(사용자·목적별 활성 1개)를 지키도록 사용·폐기·활성 각 1건
        Instant issued = now.minus(10, ChronoUnit.MINUTES);
        insertToken(limited, "1", issued, issued.plusSeconds(30), null);    // 사용 완료
        insertToken(limited, "2", issued, null, issued.plusSeconds(40));    // 폐기
        insertToken(limited, "3", issued, null, null);                      // 활성(만료 = 발급 + 15분, 아직 유효)
        List<Map<String, Object>> limitedBefore = tokens(limited);
        capturedMail.expect(1);

        // 메일 작업자는 하나(FIFO)라 마지막 요청(있는 계정)의 메일이 도착하면 앞 요청에 메일이 있었다면 이미 도착했다
        Res unknown = request("x4-nobody@example.com");
        Res overLimit = request("x4-limited@example.com");
        Res normal = request("x4-exists@example.com");

        for (Res r : List.of(unknown, overLimit, normal)) {
            assertAccepted(r);
        }
        assertThat(unknown.body()).isEqualTo(normal.body()).isEqualTo(overLimit.body());
        assertThat(stableHeaders(unknown)).isEqualTo(stableHeaders(normal)).isEqualTo(stableHeaders(overLimit));

        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        assertThat(capturedMail.sent().getFirst().to()).isEqualTo("x4-exists@example.com");
        assertThat(tokens(existing)).hasSize(1);
        assertThat(tokens(limited)).isEqualTo(limitedBefore);                // 한도 초과: 발급·폐기 없음
        assertThat(tokenCount()).isEqualTo(4);
        for (long id : List.of(existing, limited)) {                        // 재설정 요청은 이메일 인증 토큰을 바꾸지 않는다 (X5)
            assertThat(verificationTokens(id)).singleElement().satisfies(t -> {
                assertThat(t.get("used_at")).isNull();
                assertThat(t.get("revoked_at")).isNull();
            });
        }
    }

    @Test
    void theRequestNeedsNoAuthenticationAndAnInvalidBearerBehavesLikeLogin() {
        signup("x4-auth@example.com");
        Res anonymous = request("x4-auth@example.com");
        assertAccepted(anonymous);

        Res loginWithBadBearer = postJson("/api/v1/auth/login", signupJson("x4-auth@example.com", PASSWORD),
                "Authorization", "Bearer not-a-jwt");
        Res resetWithBadBearer = request("x4-auth@example.com", "Authorization", "Bearer not-a-jwt");
        assertThat(resetWithBadBearer.status()).isEqualTo(loginWithBadBearer.status());   // 기존 공개 경로와 같은 동작
    }

    // ------------------------------------------------------------------ 발급·메일

    @Test
    void anExistingAccountGetsOneHashedTokenAndTheFinScopeMailWithATrustedFragmentLink() throws Exception {
        long userId = signup("x4-mail@example.com");
        capturedMail.expect(1);

        Res r = request("x4-mail@example.com", "Forwarded", "host=evil.example;proto=https",
                "X-Forwarded-Host", "evil.example", "X-Forwarded-Proto", "https", "Origin", TEST_CORS_ORIGIN);

        assertAccepted(r);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        AccountMail mail = capturedMail.sent().getFirst();
        assertThat(mail.to()).isEqualTo("x4-mail@example.com");
        assertThat(mail.subject()).isEqualTo("[FinScope] 비밀번호 재설정 안내");
        assertThat(mail.logPurpose()).isEqualTo("PASSWORD_RESET");
        String raw = tokenFrom(mail);
        assertThat(mail.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "비밀번호 재설정이 요청되었습니다.",
                "아래 링크를 통해 새로운 비밀번호를 설정해 주세요.",
                "",
                TEST_CORS_ORIGIN + "/password-reset#token=" + raw,
                "",
                "재설정 링크는 발급 후 15분 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 요청하지 않았다면 이 메일을 무시해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(mail.body()).doesNotContain("evil.example", "?token=");

        List<Map<String, Object>> rows = tokens(userId);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.getFirst();
        assertThat(row.get("purpose")).isEqualTo("PASSWORD_RESET");
        assertThat(row.get("token_hash")).isEqualTo(AccountTokenCodec.hash(raw));   // 해시만 저장
        assertThat(((Number) row.get("id")).longValue()).isEqualTo(mail.tokenId());
        assertThat(row.get("used_at")).isNull();
        assertThat(row.get("revoked_at")).isNull();
        Instant created = ((Timestamp) row.get("created_at")).toInstant();
        Instant expires = ((Timestamp) row.get("expires_at")).toInstant();
        assertThat(java.time.Duration.between(created, expires)).isEqualTo(java.time.Duration.ofMinutes(15));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE token_hash = ?", Integer.class, raw))
                .isZero();                                                     // 원문은 저장하지 않는다
        assertThat(r.body()).doesNotContain(raw);
    }

    @Test
    void aSecondRequestRevokesThePreviousTokenAndOnlyTheNewestCanBeUsed() throws Exception {
        long userId = signup("x4-reissue@example.com");
        capturedMail.expect(2);

        assertAccepted(request("x4-reissue@example.com"));
        assertAccepted(request("x4-reissue@example.com"));

        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        List<AccountMail> sent = capturedMail.sent();
        String first = tokenFrom(sent.get(0));
        String second = tokenFrom(sent.get(1));
        assertThat(first).isNotEqualTo(second);
        List<Map<String, Object>> rows = tokens(userId);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("revoked_at")).isNotNull();
        assertThat(rows.get(1).get("revoked_at")).isNull();
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM account_tokens
                WHERE user_id = ? AND purpose = 'PASSWORD_RESET' AND used_at IS NULL AND revoked_at IS NULL
                """, Integer.class, userId)).isEqualTo(1);                     // 활성 재설정 토큰은 최대 1개
        // 2026-12-11 재검증 수정 C: 회원가입(X5)의 활성 EMAIL_VERIFICATION 토큰 1개는 재설정 요청과 무관하게 그대로다
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM account_tokens
                WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION' AND used_at IS NULL AND revoked_at IS NULL
                """, Integer.class, userId)).isEqualTo(1);

        Res old = postJson(CONFIRM, json("token", first, "newPassword", "N3w-Passw0rd!"));
        assertThat(old.status()).isEqualTo(400);
        assertThat(old.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
        assertThat(postJson(CONFIRM, json("token", second, "newPassword", "N3w-Passw0rd!")).status()).isEqualTo(204);
    }

    @Test
    void theEmailLookupIgnoresCaseLikeLoginAndMailGoesToTheStoredAddress() throws Exception {
        long userId = signup("x4-case@example.com");
        capturedMail.expect(1);

        assertAccepted(request("X4-Case@Example.COM"));

        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent().getFirst().to()).isEqualTo("x4-case@example.com");
        assertThat(tokens(userId)).hasSize(1);
    }

    @Test
    void anAdminAccountFollowsTheSamePolicyAndIsNotLocked() throws Exception {
        long adminId = signup("x4-admin@example.com");
        jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", adminId);
        capturedMail.expect(1);

        assertAccepted(request("x4-admin@example.com"));

        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokens(adminId)).hasSize(1);
        Res login = postJson("/api/v1/auth/login", signupJson("x4-admin@example.com", PASSWORD));
        assertThat(login.status()).isEqualTo(200);                            // 요청만으로 계정을 잠그지 않는다
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, adminId)).isZero();
    }

    // ------------------------------------------------------------------ 형식 오류·알 수 없는 필드

    @Test
    void invalidEmailAndUnknownFieldsAre400AndWriteNothing() {
        signup("x4-format@example.com");

        Res badEmail = request("not-an-email");
        assertThat(badEmail.status()).isEqualTo(400);
        assertThat(badEmail.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(badEmail.json().get("errors").findValuesAsString("field")).containsExactly("email");
        assertThat(badEmail.body()).doesNotContain("not-an-email");

        Res blank = request("   ");
        assertThat(blank.status()).isEqualTo(400);
        assertThat(blank.json().get("errors").findValuesAsString("field")).contains("email");

        Res unknown = postJson(PATH, json("email", "x4-format@example.com", "userId", 1));
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");
        assertThat(unknown.json().get("errors").get(0).get("reason").asString()).isEqualTo("unknown or not allowed field");

        assertThat(tokenCount()).isZero();
        assertThat(capturedMail.sent()).isEmpty();
    }

    // ------------------------------------------------------------------ 실제 내부 오류는 202로 숨기지 않는다

    @Test
    void aDatabaseErrorWhileIssuingIs500AndNotHiddenAs202() throws Exception {
        long userId = signup("x4-500@example.com");
        doThrow(new DataAccessResourceFailureException("x4 injected insert failure"))
                .when(spy()).insert(anyLong(), eq(AccountTokenPurpose.PASSWORD_RESET), anyString(), any(), any());

        Res r = request("x4-500@example.com", "X-Request-Id", "trace-x4-500");

        assertThat(r.status()).isEqualTo(500);
        assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(r.json().get("traceId").asString()).isEqualTo("trace-x4-500");
        assertThat(r.body()).doesNotContain("x4 injected", "account_tokens", "Exception", "x4-500@example.com");
        assertThat(tokens(userId)).isEmpty();                                 // 폐기·INSERT 모두 롤백
        List<Map<String, Object>> verificationBefore = verificationTokens(userId);
        assertThat(verificationBefore).hasSize(1);                            // 회원가입의 인증 토큰은 그대로 (X5)
        assertThat(capturedMail.sent()).isEmpty();                            // 롤백 → 메일 등록 없음

        reset(spy());
        capturedMail.expect(1);
        assertAccepted(request("x4-500@example.com"));
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);                           // 실패한 요청의 메일은 없었다(작업자 FIFO)
        assertThat(tokens(userId)).hasSize(1);
        Set<String> purposes = new TreeSet<>();
        jdbcTemplate.queryForList("SELECT purpose FROM account_tokens WHERE user_id = ?", String.class, userId).forEach(purposes::add);
        // X5: 회원가입의 이메일 인증 토큰 + 이번 재설정 토큰. 재설정 쪽 실패·재시도는 인증 토큰을 바꾸지 않는다
        assertThat(purposes).containsExactly("EMAIL_VERIFICATION", "PASSWORD_RESET");
        assertThat(verificationTokens(userId)).isEqualTo(verificationBefore);
    }
}
