package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.context.annotation.Import;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.auth.dto.EmailVerificationAcceptedResponse;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (PX X5, API §9.2 {@code POST /api/v1/auth/email-verification/request}, SPEC §10.3·§10.4 R12, 2026-12-11 결정 1·3):
 * 실제 PostgreSQL·실제 HTTP, 시각은 {@link MutableClock}(실시간 대기 없음).
 * <ul>
 *   <li>미인증 사용자 202·확정 본문, 기존 활성 토큰 폐기·새 토큰 1개·새 토큰 링크의 메일 1통(커밋 뒤), token_version·기존 JWT 그대로</li>
 *   <li>이미 인증 204·본문 없음, 토큰·메일·DB 한도 확인 없음</li>
 *   <li>회원가입 토큰도 사용자별 한도에 센다: 정확히 60초 뒤 허용·59초 429, 1시간 3건(사용·폐기·만료 포함) 429, 정확히 1시간 전 발급은 세지 않음,
 *       Retry-After는 실제 남은 초(늦은 해제 시각·올림), 한도 거부는 기존 토큰을 바꾸지 않음</li>
 *   <li>인증 없음·위조 토큰 401, 삭제된 사용자의 토큰 401, 사용자 id는 JWT에서만</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
class EmailVerificationRequestIntegrationTest extends HttpApiTest {

    private static final Instant T0 = Instant.parse("2026-12-11T01:00:00Z");
    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String PASSWORD = "Passw0rd!x5req";
    private static final Pattern LINK_TOKEN = Pattern.compile("/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(T0);
    }

    private record Account(long id, String jwt, AccountMail signupMail) {
    }

    private Account signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        AccountMail mail = EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        Res login = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return new Account(id, login.json().get("accessToken").asString(), mail);
    }

    private String login(String email) {
        Res login = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        return login.json().get("accessToken").asString();
    }

    private Res request(String jwt) {
        return postJson(REQUEST, "", "Authorization", bearer(jwt));
    }

    private List<Map<String, Object>> tokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, token_hash, created_at, expires_at, used_at, revoked_at FROM account_tokens
                WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION' ORDER BY id
                """, userId);
    }

    private long active(long userId) {
        return tokens(userId).stream().filter(r -> r.get("used_at") == null && r.get("revoked_at") == null).count();
    }

    private long tokenVersion(long userId) {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, userId);
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private static final String INTERVAL_MESSAGE = "1분 후 다시 요청해 주세요.";
    private static final String HOURLY_MESSAGE = "1시간 이후 다시 요청해 주세요.";

    /** 사용자별 발급 제한 429: 공통 코드·상태, 실제 남은 초의 Retry-After, 제한 종류별 확정 문구(둘 다면 1시간 문구) */
    private static void assertTooMany(Res r, String retryAfter, String message) {
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(r.json().get("message").asString()).isEqualTo(message);
        assertThat(r.json().has("errors")).isFalse();
    }

    /** 재요청 1회: 202와 인증 메일 1통을 확인하고 캡처를 비운다 */
    private AccountMail requestOnce(Account a) throws InterruptedException {
        capturedMail.expect(1);
        Res r = request(a.jwt());
        assertThat(r.status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        AccountMail mail = capturedMail.sent().getFirst();
        capturedMail.clear();
        return mail;
    }

    // ------------------------------------------------------------------ 202 · 204

    @Test
    void anUnverifiedUserGets202AndANewTokenThatReplacesTheSignupToken() throws Exception {
        Account a = signup("x5-req-ok@example.com");
        long signupToken = a.signupMail().tokenId();
        clock.set(T0.plusSeconds(60));                                       // 정확히 60초 뒤: 허용

        capturedMail.expect(1);
        Res r = request(a.jwt());

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.json().size()).isEqualTo(1);
        assertThat(r.json().get("message").asString()).isEqualTo(EmailVerificationAcceptedResponse.MESSAGE);
        assertThat(r.body()).doesNotContain("token", "x5-req-ok");
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        AccountMail mail = capturedMail.sent().getFirst();
        assertThat(mail.to()).isEqualTo("x5-req-ok@example.com");
        assertThat(mail.subject()).isEqualTo(EmailVerificationMails.SUBJECT);
        assertThat(mail.logPurpose()).isEqualTo("EMAIL_VERIFICATION");

        List<Map<String, Object>> rows = tokens(a.id());
        assertThat(rows).hasSize(2);
        assertThat(((Number) rows.get(0).get("id")).longValue()).isEqualTo(signupToken);
        assertThat(rows.get(0).get("revoked_at")).isNotNull();               // 기존 활성 토큰 폐기
        assertThat(rows.get(1).get("revoked_at")).isNull();
        assertThat(rows.get(1).get("used_at")).isNull();
        assertThat(((Number) rows.get(1).get("id")).longValue()).isEqualTo(mail.tokenId());
        assertThat(rows.get(1).get("token_hash")).isEqualTo(AccountTokenCodec.hash(tokenFrom(mail)));
        assertThat(((Timestamp) rows.get(1).get("created_at")).toInstant()).isEqualTo(T0.plusSeconds(60));
        assertThat(((Timestamp) rows.get(1).get("expires_at")).toInstant()).isEqualTo(T0.plusSeconds(60).plus(Duration.ofHours(24)));
        assertThat(tokenFrom(mail)).isNotEqualTo(tokenFrom(a.signupMail()));
        assertThat(active(a.id())).isEqualTo(1);

        assertThat(tokenVersion(a.id())).isZero();
        Res me = get("/api/v1/me", "Authorization", bearer(a.jwt()));           // 기존 JWT 유지, 새 JWT 발급 없음
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("emailVerified").asBoolean()).isFalse();
    }

    @Test
    void anAlreadyVerifiedUserGets204WithoutBodyTokenOrMail() throws Exception {
        Account a = signup("x5-req-verified@example.com");
        jdbcTemplate.update("UPDATE users SET email_verified_at = ? WHERE id = ?", Timestamp.from(T0.minusSeconds(5)), a.id());
        List<Map<String, Object>> before = tokens(a.id());
        // 1시간 3건 한도를 이미 채워 둔다: 인증된 사용자는 DB 한도를 확인하지 않으므로 429가 아니다
        for (int i = 1; i <= 3; i++) {
            jdbcTemplate.update("""
                    INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, revoked_at)
                    VALUES (?, 'EMAIL_VERIFICATION', ?, ?, ?, ?)
                    """, a.id(), AccountTokenCodec.hash(new AccountTokenCodec().newRawToken()), Timestamp.from(T0.minusSeconds(i)),
                    Timestamp.from(T0.plus(Duration.ofHours(24))), Timestamp.from(T0));
        }
        int rowsBefore = tokens(a.id()).size();

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        Res r = request(a.jwt());

        assertThat(r.status()).isEqualTo(204);
        assertThat(r.body()).isEmpty();
        assertThat(r.header("Retry-After")).isNull();
        assertThat(tokens(a.id())).hasSize(rowsBefore);
        assertThat(tokens(a.id()).getFirst()).isEqualTo(before.getFirst());
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at FROM users WHERE id = ?", Timestamp.class, a.id())
                .toInstant()).isEqualTo(T0.minusSeconds(5));
    }

    // ------------------------------------------------------------------ 사용자별 발급 제한

    @Test
    void theSignupTokenStartsTheSixtySecondIntervalAndALimitedRequestChangesNothing() throws Exception {
        Account a = signup("x5-req-interval@example.com");
        List<Map<String, Object>> before = tokens(a.id());

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        clock.set(T0.plusSeconds(30));
        assertTooMany(request(a.jwt()), "30", INTERVAL_MESSAGE);
        clock.set(T0.plusSeconds(59));
        assertTooMany(request(a.jwt()), "1", INTERVAL_MESSAGE);
        clock.set(T0.plusSeconds(59).plusMillis(500));
        assertTooMany(request(a.jwt()), "1", INTERVAL_MESSAGE);                               // 0.5초 → 올림 1

        assertThat(tokens(a.id())).isEqualTo(before);                        // 폐기·발급 없음
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();

        clock.set(T0.plusSeconds(60));
        requestOnce(a);
        assertThat(tokens(a.id())).hasSize(2);
    }

    @Test
    void threeIssuesInTheLastHourIncludingTheSignupTokenAreTheHourlyLimitUntilTheOldestIsExactlyOneHourOld() throws Exception {
        Account a = signup("x5-req-hourly@example.com");                    // 1: T0 (회원가입)
        clock.set(T0.plusSeconds(60));
        requestOnce(a);                                                      // 2: T0+60 (회원가입 토큰 폐기)
        clock.set(T0.plusSeconds(120));
        requestOnce(a);                                                      // 3: T0+120
        List<Map<String, Object>> three = tokens(a.id());
        assertThat(three).hasSize(3);

        clock.set(T0.plusSeconds(150));                                      // 두 제한 모두: 간격 30초·1시간 3450초 → 늦은 쪽, 1시간 문구
        assertTooMany(request(a.jwt()), "3450", HOURLY_MESSAGE);
        clock.set(T0.plusSeconds(180));
        assertTooMany(request(a.jwt()), "3420", HOURLY_MESSAGE);                             // T0 + 1h − (T0 + 180초), 3600으로 고정하지 않음
        clock.set(T0.plus(Duration.ofMinutes(30)));
        assertThat(tokens(a.id())).isEqualTo(three);
        String jwt = login("x5-req-hourly@example.com");                    // 60분 JWT 만료 전에 새로 받는다(검증 대상 아님)
        assertTooMany(request(jwt), "1800", HOURLY_MESSAGE);
        clock.set(T0.plus(Duration.ofHours(1)).minusNanos(1_000));          // 1시간 − 1마이크로초: 3건 모두 셈
        jwt = login("x5-req-hourly@example.com");
        assertTooMany(request(jwt), "1", HOURLY_MESSAGE);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(tokens(a.id())).isEqualTo(three);

        clock.set(T0.plus(Duration.ofHours(1)));                             // 정확히 1시간: 회원가입 발급은 세지 않음 → 2건, 간격도 지남
        capturedMail.expect(1);
        assertThat(request(jwt).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokens(a.id())).hasSize(4);
        assertThat(active(a.id())).isEqualTo(1);
    }

    @Test
    void usedRevokedAndExpiredTokensAllCountTowardTheHourlyLimit() throws Exception {
        Account a = signup("x5-req-history@example.com");
        jdbcTemplate.update("UPDATE account_tokens SET created_at = ?, revoked_at = ? WHERE id = ?",
                Timestamp.from(T0.minus(Duration.ofMinutes(50))), Timestamp.from(T0.minus(Duration.ofMinutes(40))),
                a.signupMail().tokenId());                                   // 폐기
        jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at)
                VALUES (?, 'EMAIL_VERIFICATION', ?, ?, ?, ?)
                """, a.id(), AccountTokenCodec.hash(new AccountTokenCodec().newRawToken()), Timestamp.from(T0.minus(Duration.ofMinutes(40))),
                Timestamp.from(T0.plus(Duration.ofHours(23))), Timestamp.from(T0.minus(Duration.ofMinutes(39))));   // 사용
        jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'EMAIL_VERIFICATION', ?, ?, ?)
                """, a.id(), AccountTokenCodec.hash(new AccountTokenCodec().newRawToken()), Timestamp.from(T0.minus(Duration.ofMinutes(30))),
                Timestamp.from(T0.minus(Duration.ofMinutes(1))));          // 만료 (활성 조건 아님)
        List<Map<String, Object>> before = tokens(a.id());

        assertTooMany(request(a.jwt()), "600", HOURLY_MESSAGE);                              // 가장 오래된 50분 전 + 1h
        assertThat(tokens(a.id())).isEqualTo(before);
        assertThat(capturedMail.sent()).isEmpty();
    }

    @Test
    void passwordResetTokensDoNotCountTowardTheVerificationLimit() throws Exception {
        Account a = signup("x5-req-purpose@example.com");
        for (int i = 1; i <= 3; i++) {
            jdbcTemplate.update("""
                    INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, revoked_at)
                    VALUES (?, 'PASSWORD_RESET', ?, ?, ?, ?)
                    """, a.id(), AccountTokenCodec.hash(new AccountTokenCodec().newRawToken()), Timestamp.from(T0.plusSeconds(i)),
                    Timestamp.from(T0.plusSeconds(900)), i < 3 ? Timestamp.from(T0.plusSeconds(i + 1)) : null);
        }
        clock.set(T0.plusSeconds(61));
        requestOnce(a);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM account_tokens WHERE user_id = ? AND purpose = 'PASSWORD_RESET' AND revoked_at IS NULL
                """, Integer.class, a.id())).isEqualTo(1);                   // 다른 목적 토큰은 바꾸지 않는다
    }

    // ------------------------------------------------------------------ 인증

    @Test
    void theEndpointRequiresAuthenticationAndIgnoresAnyUserIdInTheRequest() throws Exception {
        Res none = postJson(REQUEST, "");
        assertThat(none.status()).isEqualTo(401);
        assertThat(none.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(postJson(REQUEST, "", "Authorization", "Bearer not-a-jwt").status()).isEqualTo(401);

        Account a = signup("x5-req-owner@example.com");
        Account b = signup("x5-req-other@example.com");
        clock.set(T0.plusSeconds(60));
        capturedMail.expect(1);
        assertThat(postJson(REQUEST + "?userId=" + b.id(), "", "Authorization", bearer(a.jwt())).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).extracting(AccountMail::to).containsExactly("x5-req-owner@example.com");
        assertThat(tokens(a.id())).hasSize(2);
        assertThat(tokens(b.id())).hasSize(1);                               // 다른 사용자는 그대로
    }

    @Test
    void aDeletedUsersTokenIs401AndCreatesNothing() throws Exception {
        Account a = signup("x5-req-deleted@example.com");
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", a.id());       // account_tokens는 ON DELETE CASCADE
        clock.set(T0.plusSeconds(60));

        Res r = request(a.jwt());

        assertThat(r.status()).isEqualTo(401);
        assertThat(r.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isZero();
        assertThat(capturedMail.sent()).isEmpty();
    }
}
