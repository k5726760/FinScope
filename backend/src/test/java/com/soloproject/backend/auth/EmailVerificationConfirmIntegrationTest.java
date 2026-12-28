package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (PX X5, API §9.2 {@code POST /api/v1/auth/email-verification/confirm}, SPEC §10.2·§10.4 R12, 2026-12-11 결정 2·4·7):
 * 실제 PostgreSQL·실제 HTTP, 시각은 {@link MutableClock}.
 * <ul>
 *   <li>유효한 회원가입 토큰 204·본문 없음: used_at·email_verified_at = 현재 시각, token_version·기존 JWT 그대로, /me emailVerified true,
 *       인증 완료 메일 없음, 인증 없이 호출</li>
 *   <li>이미 인증된 사용자의 유효한 미사용 토큰도 204로 소비하고 기존 email_verified_at 유지</li>
 *   <li>재사용·재요청으로 폐기·만료(정확히 expires_at 포함)·위조·목적 혼용(재설정 토큰) → 같은 {@code 400 INVALID_TOKEN}·같은 본문,
 *       아무것도 바뀌지 않음</li>
 *   <li>null·빈 값·공백·256자 초과·잘못된 JSON·알 수 없는 필드 → {@code 400 INVALID_REQUEST}, 그 밖의 형식 오류(앞뒤 공백 포함) → INVALID_TOKEN</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
class EmailVerificationConfirmIntegrationTest extends HttpApiTest {

    private static final Instant T0 = Instant.parse("2026-12-11T02:00:00Z");
    private static final String CONFIRM = "/api/v1/auth/email-verification/confirm";
    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String PASSWORD = "Passw0rd!x5conf";
    private static final Pattern LINK_TOKEN = Pattern.compile("/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(T0);
    }

    private record Account(long id, String jwt, String raw, long tokenId) {
    }

    private Account signup(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, PASSWORD)).status()).isEqualTo(201);
        AccountMail mail = EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        Res login = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return new Account(id, login.json().get("accessToken").asString(), tokenFrom(mail), mail.tokenId());
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private Res confirm(String raw) {
        return postJson(CONFIRM, json("token", raw));
    }

    private Map<String, Object> user(long id) {
        return jdbcTemplate.queryForMap("SELECT password_hash, token_version, email_verified_at, ledger_version FROM users WHERE id = ?", id);
    }

    private Map<String, Object> token(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    private static Instant at(Object timestamp) {
        return ((Timestamp) timestamp).toInstant();
    }

    private static void assertInvalidToken(Res r, String raw) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
        assertThat(r.json().get("message").asString()).isEqualTo("링크가 만료되었거나 사용할 수 없습니다.");
        assertThat(r.json().has("errors")).isFalse();
        // 공통 오류 형식의 네 필드만 있다: 입력 원문을 돌려주는 별도 필드가 없다(짧은 입력 포함)
        assertThat(r.json().size()).isEqualTo(4);
        assertThat(r.json().has("code") && r.json().has("message") && r.json().has("timestamp") && r.json().has("traceId")).isTrue();
        // 원문 노출 검사는 본문 키·값과 우연히 겹치지 않는 식별 가능한 길이의 입력에만 한다(2026-12-11 재검증 수정 B:
        // 1글자 "a"는 JSON 키에 들어 있어 오탐). 실패 메시지에 입력 원문을 싣지 않는다.
        if (raw != null && raw.length() >= RAW_LEAK_CHECK_MIN_LENGTH) {
            assertThat(r.body().contains(raw)).withFailMessage("response body contains the submitted token").isFalse();
        }
    }

    /** 원문 노출 검사 최소 길이: 실제 토큰(43자)과 그 변형은 모두 대상, 1글자 입력만 제외된다 */
    private static final int RAW_LEAK_CHECK_MIN_LENGTH = 16;

    private static void assertInvalidRequest(Res r) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    // ------------------------------------------------------------------ 성공

    @Test
    void theSignupTokenVerifiesTheEmailWithoutAuthenticationAndKeepsTheJwt() throws Exception {
        Account a = signup("x5-conf-ok@example.com");
        Map<String, Object> before = user(a.id());
        clock.set(T0.plus(Duration.ofHours(2)));
        Instant now = clock.instant();
        // 기존 JWT(1시간)는 만료되었을 수 있으므로 새로 받는다: confirm 자체는 인증 없이 호출한다
        String jwt = postJson("/api/v1/auth/login", signupJson("x5-conf-ok@example.com", PASSWORD)).json().get("accessToken").asString();

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        Res r = confirm(a.raw());

        assertThat(r.status()).isEqualTo(204);
        assertThat(r.body()).isEmpty();
        Map<String, Object> after = user(a.id());
        assertThat(at(after.get("email_verified_at"))).isEqualTo(now);
        assertThat(after.get("token_version")).isEqualTo(before.get("token_version"));
        assertThat(after.get("password_hash")).isEqualTo(before.get("password_hash"));
        assertThat(after.get("ledger_version")).isEqualTo(before.get("ledger_version"));   // 분석 버전·Outbox와 무관
        assertThat(at(token(a.tokenId()).get("used_at"))).isEqualTo(now);
        assertThat(token(a.tokenId()).get("revoked_at")).isNull();
        Res me = get("/api/v1/me", "Authorization", bearer(jwt));
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("emailVerified").asBoolean()).isTrue();
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();                            // 인증 완료 메일 없음 (결정 7)
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();

        assertInvalidToken(confirm(a.raw()), a.raw());                        // 재사용
        assertThat(at(user(a.id()).get("email_verified_at"))).isEqualTo(now);
    }

    @Test
    void theExistingJwtStaysValidAfterVerification() throws Exception {
        Account a = signup("x5-conf-jwt@example.com");
        clock.set(T0.plusSeconds(10));
        assertThat(confirm(a.raw()).status()).isEqualTo(204);
        Res me = get("/api/v1/me", "Authorization", bearer(a.jwt()));
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("emailVerified").asBoolean()).isTrue();
        assertThat(postJson(REQUEST, "", "Authorization", bearer(a.jwt())).status()).isEqualTo(204);   // 이미 인증
    }

    @Test
    void aValidUnusedTokenOfAnAlreadyVerifiedUserIsConsumedAndTheFirstTimeIsKept() throws Exception {
        Account a = signup("x5-conf-already@example.com");
        Instant first = T0.minus(Duration.ofDays(3));
        jdbcTemplate.update("UPDATE users SET email_verified_at = ? WHERE id = ?", Timestamp.from(first), a.id());
        clock.set(T0.plusSeconds(30));

        Res r = confirm(a.raw());

        assertThat(r.status()).isEqualTo(204);
        assertThat(at(user(a.id()).get("email_verified_at"))).isEqualTo(first);
        assertThat(((Number) user(a.id()).get("token_version")).longValue()).isZero();
        assertThat(at(token(a.tokenId()).get("used_at"))).isEqualTo(T0.plusSeconds(30));
        assertInvalidToken(confirm(a.raw()), a.raw());
    }

    // ------------------------------------------------------------------ INVALID_TOKEN

    @Test
    void aTokenRevokedByAResendIsInvalidAndTheNewOneWorks() throws Exception {
        Account a = signup("x5-conf-revoked@example.com");
        clock.set(T0.plusSeconds(60));
        capturedMail.expect(1);
        assertThat(postJson(REQUEST, "", "Authorization", bearer(a.jwt())).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        String fresh = tokenFrom(capturedMail.sent().getFirst());

        Res revoked = confirm(a.raw());
        assertInvalidToken(revoked, a.raw());
        assertThat(user(a.id()).get("email_verified_at")).isNull();
        assertThat(token(a.tokenId()).get("used_at")).isNull();

        assertThat(confirm(fresh).status()).isEqualTo(204);
        assertThat(user(a.id()).get("email_verified_at")).isNotNull();
    }

    @Test
    void anExpiredTokenIsInvalidFromExactlyItsExpiryTime() throws Exception {
        Account a = signup("x5-conf-expired@example.com");
        Instant expires = at(jdbcTemplate.queryForObject("SELECT expires_at FROM account_tokens WHERE id = ?", Timestamp.class, a.tokenId()));
        assertThat(expires).isEqualTo(T0.plus(Duration.ofHours(24)));

        clock.set(expires);                                                   // expires_at > now 아님 → 만료
        assertInvalidToken(confirm(a.raw()), a.raw());
        clock.set(expires.plusSeconds(1));
        assertInvalidToken(confirm(a.raw()), a.raw());
        assertThat(token(a.tokenId()).get("used_at")).isNull();
        assertThat(user(a.id()).get("email_verified_at")).isNull();

        clock.set(expires.minusNanos(1_000));                                 // 1마이크로초 전: 유효
        assertThat(confirm(a.raw()).status()).isEqualTo(204);
    }

    @Test
    void forgedAndWrongPurposeTokensAreTheSameInvalidTokenAndChangeNothing() throws Exception {
        Account a = signup("x5-conf-purpose@example.com");
        String resetRaw = CODEC.newRawToken();
        long resetId = jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?) RETURNING id
                """, Long.class, a.id(), AccountTokenCodec.hash(resetRaw), Timestamp.from(T0), Timestamp.from(T0.plusSeconds(900)));
        Map<String, Object> before = user(a.id());
        String unknown = CODEC.newRawToken();

        Res wrongPurpose = confirm(resetRaw);
        Res forged = confirm(unknown);

        assertInvalidToken(wrongPurpose, resetRaw);
        assertInvalidToken(forged, unknown);
        assertThat(wrongPurpose.json().get("message")).isEqualTo(forged.json().get("message"));
        assertThat(token(resetId).get("used_at")).isNull();                   // 재설정 토큰은 그대로
        assertThat(token(a.tokenId()).get("used_at")).isNull();
        assertThat(user(a.id())).isEqualTo(before);
    }

    // ------------------------------------------------------------------ 입력 형식

    @Test
    void missingBlankOrTooLongTokensAreInvalidRequestOnTheTokenField() throws Exception {
        for (String body : new String[] {"{}", "{\"token\":null}", "{\"token\":\"\"}", "{\"token\":\"   \"}",
                "{\"token\":\"" + "a".repeat(257) + "\"}"}) {
            Res r = postJson(CONFIRM, body);
            assertInvalidRequest(r);
            assertThat(r.json().get("errors").get(0).get("field").asString()).isEqualTo("token");
            assertThat(r.body()).doesNotContain("aaaaaaaaaa");
        }
    }

    @Test
    void brokenJsonAndUnknownFieldsAreInvalidRequest() throws Exception {
        assertInvalidRequest(postJson(CONFIRM, "{broken json"));
        Res unknownField = postJson(CONFIRM, "{\"token\":\"" + CODEC.newRawToken() + "\",\"userId\":1}");
        assertInvalidRequest(unknownField);
        assertThat(unknownField.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");
    }

    @Test
    void otherMalformedTokensAreInvalidTokenAndAreNotTrimmed() throws Exception {
        Account a = signup("x5-conf-format@example.com");
        for (String raw : new String[] {"a", "a".repeat(256), a.raw().substring(1), a.raw() + "A", " " + a.raw(), a.raw() + " ",
                "+" + a.raw().substring(1), "가" + a.raw().substring(1)}) {
            assertInvalidToken(confirm(raw), raw.isBlank() ? null : raw.strip());
        }
        assertThat(token(a.tokenId()).get("used_at")).isNull();
        assertThat(user(a.id()).get("email_verified_at")).isNull();
        assertThat(confirm(a.raw()).status()).isEqualTo(204);                // 원래 토큰은 그대로 유효
    }
}
