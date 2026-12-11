package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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
import com.soloproject.backend.support.CapturingAccountMailSender;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PX X5, SPEC §10.4 R12, API §9.2, 2026-12-11 결정 5·6·8): 회원가입의 최초 이메일 인증 토큰과 인증 메일.
 * <ul>
 *   <li>회원가입 응답(201·본문·Location)은 기존 그대로이고, 같은 트랜잭션에서 EMAIL_VERIFICATION 토큰 1건(해시만, 24시간)이 생긴다</li>
 *   <li>커밋 후 FinScope 인증 메일 1통(확정 제목·본문, 설정 기준 주소 + {@code /email-verification#token=}). {@code /me}는 아직 미인증</li>
 *   <li>중복 이메일은 기존 409 EMAIL_ALREADY_EXISTS + 확정 문구이고 토큰·메일이 없다</li>
 *   <li>토큰 INSERT 실패는 가입 전체 롤백(500, 사용자·토큰·메일 없음)이며 409로 바뀌지 않는다</li>
 *   <li>커밋 후 메일 발송 실패는 가입 201·사용자·토큰을 바꾸지 않는다</li>
 * </ul>
 * {@link #awaitSignupMailThenClear}는 회원가입을 하는 X4·X5 통합 테스트가 함께 쓰는 비동기 메일 격리 도우미다.
 */
class EmailVerificationSignupIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!x5sign";
    private static final Pattern LINK_TOKEN = Pattern.compile("#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final long MAIL_WAIT_SECONDS = 10;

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

    /**
     * 회원가입이 커밋 후 보내는 이메일 인증 메일이 {@code email}로 도착할 때까지(최대 10초) 기다리고, 그 주소로 온 인증 메일이 정확히 1통인지
     * 확인한 뒤 캡처를 비운다(X5 비동기 메일 격리). 메일 작업자는 하나(FIFO)라 이 메일이 도착했으면 그보다 먼저 큐에 들어간 메일(이전 테스트의
     * 메일 포함)도 모두 도착했으므로, 비운 뒤에는 앞선 메일이 섞이지 않는다. {@code Thread.sleep} 없이 캡처의 도착 대기만 쓴다.
     *
     * @return 비우기 전에 확인한 인증 메일
     */
    static AccountMail awaitSignupMailThenClear(CapturingAccountMailSender capturedMail, String email) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MAIL_WAIT_SECONDS);
        try {
            while (verificationMailsTo(capturedMail, email).isEmpty()) {
                capturedMail.expect(1);
                if (!verificationMailsTo(capturedMail, email).isEmpty()) {
                    break;   // expect 직전에 도착한 경우
                }
                if (System.nanoTime() >= deadline) {
                    fail("signup verification mail did not arrive within " + MAIL_WAIT_SECONDS + "s");
                }
                capturedMail.awaitDelivered(1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the signup verification mail");
        }
        List<AccountMail> mine = verificationMailsTo(capturedMail, email);
        assertThat(mine).as("signup verification mails to the new user").hasSize(1);
        AccountMail mail = mine.getFirst();
        assertThat(mail.logPurpose()).isEqualTo("EMAIL_VERIFICATION");
        assertThat(mail.tokenId()).isNotNull();
        capturedMail.clear();
        return mail;
    }

    private static List<AccountMail> verificationMailsTo(CapturingAccountMailSender capturedMail, String email) {
        return capturedMail.sent().stream()
                .filter(m -> m.to().equalsIgnoreCase(email) && EmailVerificationMails.SUBJECT.equals(m.subject()))
                .toList();
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).as("verification link in body").isTrue();
        return m.group(1);
    }

    private List<Map<String, Object>> tokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, purpose, token_hash, created_at, expires_at, used_at, revoked_at
                FROM account_tokens WHERE user_id = ? ORDER BY id
                """, userId);
    }

    private int userCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM users", Integer.class);
    }

    private int tokenCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class);
    }

    // ------------------------------------------------------------------ 최초 발급·메일

    @Test
    void signupKeepsItsResponseAndIssuesOneHashedVerificationTokenWithTheFinScopeMail() {
        String email = "x5-signup@example.com";
        Res r = postJson("/api/v1/auth/signup", signupJson(email, PASSWORD), "Forwarded", "host=evil.example;proto=https",
                "X-Forwarded-Host", "evil.example", "X-Forwarded-Proto", "https", "Origin", TEST_CORS_ORIGIN);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Location")).isEqualTo("/api/v1/me");
        assertThat(r.json().get("email").asString()).isEqualTo(email);
        assertThat(r.json().has("role")).isFalse();                           // 회원가입 응답은 기존 그대로 (X1)
        assertThat(r.json().has("emailVerified")).isFalse();
        long userId = r.json().get("userId").asLong();

        AccountMail mail = awaitSignupMailThenClear(capturedMail, email);
        String raw = tokenFrom(mail);
        assertThat(mail.to()).isEqualTo(email);
        assertThat(mail.subject()).isEqualTo("[FinScope] 이메일 인증 안내");
        assertThat(mail.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "아래 링크를 눌러 이메일 주소 인증을 완료해 주세요.",
                "",
                TEST_CORS_ORIGIN + "/email-verification#token=" + raw,
                "",
                "인증 링크는 발급 후 24시간 동안 유효하며 한 번만 사용할 수 있습니다.",
                "본인이 가입하지 않았다면 이 메일을 무시해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(mail.body()).doesNotContain("evil.example", "?token=", PASSWORD);
        assertThat(r.body()).doesNotContain(raw);

        List<Map<String, Object>> rows = tokens(userId);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.getFirst();
        assertThat(row.get("purpose")).isEqualTo("EMAIL_VERIFICATION");
        assertThat(row.get("token_hash")).isEqualTo(AccountTokenCodec.hash(raw));
        assertThat(((Number) row.get("id")).longValue()).isEqualTo(mail.tokenId());
        assertThat(row.get("used_at")).isNull();
        assertThat(row.get("revoked_at")).isNull();
        Instant created = ((Timestamp) row.get("created_at")).toInstant();
        Instant expires = ((Timestamp) row.get("expires_at")).toInstant();
        assertThat(Duration.between(created, expires)).isEqualTo(Duration.ofHours(24));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE token_hash = ?", Integer.class, raw))
                .isZero();                                                     // 원문은 저장하지 않는다

        String jwt = postJson("/api/v1/auth/login", signupJson(email, PASSWORD)).json().get("accessToken").asString();
        Res me = get("/api/v1/me", "Authorization", bearer(jwt));
        assertThat(me.json().get("emailVerified").asBoolean()).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, userId)).isZero();
    }

    // ------------------------------------------------------------------ 중복 이메일

    @Test
    void aDuplicateEmailIsTheExisting409WithTheConfirmedMessageAndCreatesNoTokenOrMail() {
        String email = "x5-dup@example.com";
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        awaitSignupMailThenClear(capturedMail, email);

        Res dup = postJson("/api/v1/auth/signup", signupJson("X5-Dup@Example.com", PASSWORD), "X-Request-Id", "trace-x5-dup");

        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.json().get("code").asString()).isEqualTo("EMAIL_ALREADY_EXISTS");
        assertThat(dup.json().get("message").asString()).isEqualTo("이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.");
        assertThat(dup.json().get("traceId").asString()).isEqualTo("trace-x5-dup");
        assertThat(dup.json().has("errors")).isFalse();
        assertThat(userCount()).isEqualTo(1);
        assertThat(tokenCount()).isEqualTo(1);

        // 중복 가입이 메일을 등록했다면 FIFO상 다음 가입의 메일보다 먼저 도착한다
        String next = "x5-dup-next@example.com";
        assertThat(postJson("/api/v1/auth/signup", signupJson(next, PASSWORD)).status()).isEqualTo(201);
        AccountMail onlyMail = awaitSignupMailThenClear(capturedMail, next);
        assertThat(onlyMail.to()).isEqualTo(next);
    }

    @Test
    void aDuplicateThatOnlyDiffersInCaseLeavesTheFirstUsersTokenUntouched() {
        String email = "x5-dup-case@example.com";
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        awaitSignupMailThenClear(capturedMail, email);
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        List<Map<String, Object>> before = tokens(userId);

        assertThat(postJson("/api/v1/auth/signup", signupJson("X5-DUP-CASE@example.com", PASSWORD)).status()).isEqualTo(409);

        assertThat(tokens(userId)).isEqualTo(before);                          // 기존 토큰 폐기·추가 없음
    }

    // ------------------------------------------------------------------ 토큰 발급 실패 = 가입 전체 롤백

    @Test
    void aTokenInsertFailureRollsBackTheWholeSignupAs500WithoutMail() {
        doThrow(new DataAccessResourceFailureException("x5 injected insert failure"))
                .when(spy()).insert(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION), anyString(), any(), any());

        Res r = postJson("/api/v1/auth/signup", signupJson("x5-rollback@example.com", PASSWORD), "X-Request-Id", "trace-x5-500");

        assertThat(r.status()).isEqualTo(500);
        assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");   // 409로 바꾸지 않는다
        assertThat(r.json().get("traceId").asString()).isEqualTo("trace-x5-500");
        assertThat(r.body()).doesNotContain("x5 injected", "account_tokens", "Exception", "x5-rollback@example.com");
        assertThat(userCount()).isZero();                                      // 사용자 INSERT도 롤백
        assertThat(tokenCount()).isZero();

        reset(spy());
        // 롤백된 가입이 메일을 등록했다면 FIFO상 다음 가입의 메일보다 먼저 도착한다
        assertThat(postJson("/api/v1/auth/signup", signupJson("x5-rollback@example.com", PASSWORD)).status()).isEqualTo(201);
        assertThat(capturedMail.sent()).allSatisfy(m -> assertThat(m.to()).isEqualTo("x5-rollback@example.com"));
        awaitSignupMailThenClear(capturedMail, "x5-rollback@example.com");     // 같은 주소의 인증 메일도 정확히 1통
        assertThat(userCount()).isEqualTo(1);
        assertThat(tokenCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 커밋 후 메일 실패

    @Test
    void aMailFailureAfterCommitKeepsTheSignupUserAndToken() throws Exception {
        capturedMail.behavior(m -> {
            throw new IllegalStateException("x5 injected smtp failure");
        });
        capturedMail.expect(1);

        Res r = postJson("/api/v1/auth/signup", signupJson("x5-mailfail@example.com", PASSWORD));

        assertThat(r.status()).isEqualTo(201);
        long userId = r.json().get("userId").asLong();
        List<Map<String, Object>> rows = tokens(userId);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().get("purpose")).isEqualTo("EMAIL_VERIFICATION");
        assertThat(rows.getFirst().get("used_at")).isNull();
        assertThat(rows.getFirst().get("revoked_at")).isNull();
        assertThat(capturedMail.awaitDelivered(2)).as("failed send is not recorded").isFalse();
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(postJson("/api/v1/auth/login", signupJson("x5-mailfail@example.com", PASSWORD)).status()).isEqualTo(200);
    }
}
