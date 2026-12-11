package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (PX X4, API §9.2, SPEC §10.1·§10.2·§10.4 R11·R13·S7, AGENTS §9.5): {@code POST /api/v1/auth/password-reset/confirm}.
 * 시각은 {@link MutableClock}으로 고정한다(만료 경계 재현, JWT·토큰 시각 모두 같은 시계).
 * <ul>
 *   <li>204·본문 없음·새 JWT 없음, 기존 JWT 전부 401, 이전 비밀번호 로그인 401·새 비밀번호 200, token_version 정확히 +1, 토큰 사용 처리</li>
 *   <li>기존과 같은 비밀번호로도 재설정 허용(X3 규칙 미적용)</li>
 *   <li>미인증이면 email_verified_at = 지금, 이미 인증된 시각은 그대로. 이메일 인증 토큰·사용·폐기 기록은 그대로</li>
 *   <li>없음·위조·형식 불일치·만료(만료 시각과 같은 시각 포함)·사용·폐기·목적 불일치·삭제된 사용자 → 같은 400 INVALID_TOKEN, 아무것도 안 바뀜</li>
 *   <li>token null·빈 값·공백·257자 → 400 INVALID_REQUEST(token), newPassword 형식·알 수 없는 필드 400 → 토큰 소비 없음</li>
 *   <li>FinScope 성공 안내 메일(링크·토큰 없음), 금융 데이터·분석 버전·Outbox 불변</li>
 * </ul>
 * 한 테스트의 확인 요청은 IP 한도(15분 10회) 안이고 로그인은 10회 이하다. 단언은 상태·코드·건수만 보고 비밀값을 증거에 남기지 않는다.
 */
@Import(MutableClock.Config.class)
class PasswordResetConfirmIntegrationTest extends HttpApiTest {

    private static final Instant NOW = Instant.parse("2026-12-10T07:00:00Z");   // 15분·1시간 창의 시작
    private static final String REQUEST = "/api/v1/auth/password-reset/request";
    private static final String PATH = "/api/v1/auth/password-reset/confirm";
    private static final String OLD = "Passw0rd!x4old";
    private static final String NEW = "N3w-Passw0rd!x4";
    private static final String INVALID_TOKEN_MESSAGE = "유효하지 않거나 만료된 인증 토큰입니다.";
    private static final Pattern LINK_TOKEN = Pattern.compile("#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(NOW);
    }

    private long signup(String email) {
        signupVerificationMail(email);
        return userId(email);
    }

    /**
     * X5부터 회원가입은 이메일 인증 토큰 1건(활성)과 인증 메일 1통을 만든다. 그 메일이 도착할 때까지 기다려 확인하고 캡처를 비운 뒤 돌려준다
     * (X5 비동기 메일 격리). 아래 메일 건수 검증은 재설정 메일만 센다. 활성 인증 토큰은 사용자당 1개(uq_account_tokens_active)이므로 이메일 인증
     * 토큰이 필요한 테스트는 따로 만들지 않고 이 메일의 토큰을 쓴다.
     */
    private AccountMail signupVerificationMail(String email) {
        assertThat(postJson("/api/v1/auth/signup", signupJson(email, OLD)).status()).isEqualTo(201);
        return EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
    }

    /** 기반 도우미 + X5 회원가입 인증 메일 격리 (위와 같은 이유) */
    @Override
    protected String signupAndLogin(String email, String password) {
        String jwt = super.signupAndLogin(email, password);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jwt;
    }

    private long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private Map<String, Object> user(long id) {
        return jdbcTemplate.queryForMap("SELECT password_hash, token_version, email_verified_at FROM users WHERE id = ?", id);
    }

    private long tokenVersion(long id) {
        return ((Number) user(id).get("token_version")).longValue();
    }

    private Res login(String email, String password) {
        return postJson("/api/v1/auth/login", signupJson(email, password));
    }

    private Res confirm(String token, String newPassword) {
        return postJson(PATH, json("token", token, "newPassword", newPassword));
    }

    /** 원문을 알고 있는 토큰 행을 직접 만든다(해시만 저장) */
    private long insertToken(long userId, AccountTokenPurpose purpose, String raw, Instant created, Instant expires,
                             Instant used, Instant revoked) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, purpose.name(), AccountTokenCodec.hash(raw), Timestamp.from(created), Timestamp.from(expires),
                used == null ? null : Timestamp.from(used), revoked == null ? null : Timestamp.from(revoked));
    }

    private long activeToken(long userId, String raw) {
        return insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, raw, NOW.minusSeconds(60), NOW.plus(Duration.ofMinutes(14)),
                null, null);
    }

    private Map<String, Object> tokenRow(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    private static String tokenFrom(AccountMail mail) {
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private static long verClaim(String jwt) {
        String payload = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
        return JSON.readTree(payload).get("ver").asLong();
    }

    private static void assertInvalidToken(Res r, String sent) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
        assertThat(r.json().get("message").asString()).isEqualTo(INVALID_TOKEN_MESSAGE);
        assertThat(r.json().has("errors")).isFalse();
        assertThat(r.header("Retry-After")).isNull();
        if (sent != null && !sent.isBlank()) {
            assertThat(r.body()).doesNotContain(sent);
        }
    }

    private void assertSuccessNotice(AccountMail m, String to) {
        assertThat(m.to()).isEqualTo(to);
        assertThat(m.subject()).isEqualTo("[FinScope] 비밀번호가 변경되었습니다");
        assertThat(m.body()).isEqualTo(String.join("\n",
                "안녕하세요. FinScope입니다.",
                "",
                "계정의 비밀번호가 정상적으로 재설정되었습니다.",
                "보안을 위해 기존 로그인 세션의 인증 토큰은 무효화되었습니다.",
                "본인이 변경하지 않았다면 즉시 비밀번호를 다시 재설정해 주세요.",
                "",
                "본 메일은 발신 전용입니다.",
                ""));
        assertThat(m.logPurpose()).isEqualTo("RESET_SUCCESS_NOTICE");
        assertThat(m.tokenId()).isNull();
    }

    // ------------------------------------------------------------------ 성공

    @Test
    void anIssuedTokenResetsThePasswordInvalidatesEveryJwtAndVerifiesTheEmail() throws Exception {
        String email = "x4-confirm@example.com";
        String first = signupAndLogin(email, OLD);                           // 로그인 1
        String second = login(email, OLD).json().get("accessToken").asString();   // 로그인 2
        long id = userId(email);
        assertThat(user(id).get("email_verified_at")).isNull();
        String hashBefore = (String) user(id).get("password_hash");
        capturedMail.expect(1);
        assertThat(postJson(REQUEST, json("email", email)).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        String raw = tokenFrom(capturedMail.sent().getFirst());
        long tokenId = capturedMail.sent().getFirst().tokenId();
        capturedMail.expect(1);

        Res res = confirm(raw, NEW);

        assertThat(res.status()).isEqualTo(204);
        assertThat(res.body()).isEmpty();                                    // 새 JWT를 주지 않는다
        assertThat(tokenVersion(id)).isEqualTo(1L);                          // 정확히 +1
        assertThat((String) user(id).get("password_hash")).isNotEqualTo(hashBefore);
        assertThat(((Timestamp) user(id).get("email_verified_at")).toInstant()).isEqualTo(NOW);   // R13
        assertThat(((Timestamp) tokenRow(tokenId).get("used_at")).toInstant()).isEqualTo(NOW);
        assertThat(tokenRow(tokenId).get("revoked_at")).isNull();
        for (String jwt : List.of(first, second)) {
            Res me = get("/api/v1/me", "Authorization", bearer(jwt));
            assertThat(me.status()).isEqualTo(401);
            assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        assertThat(login(email, OLD).status()).isEqualTo(401);              // 로그인 3
        Res fresh = login(email, NEW);                                       // 로그인 4
        assertThat(fresh.status()).isEqualTo(200);
        assertThat(verClaim(fresh.json().get("accessToken").asString())).isEqualTo(1L);
        assertThat(get("/api/v1/me", "Authorization", bearer(fresh.json().get("accessToken").asString())).json()
                .get("emailVerified").asBoolean()).isTrue();

        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(2);
        assertSuccessNotice(capturedMail.sent().get(1), email);
        assertThat(capturedMail.sent().get(1).body()).doesNotContain(raw, NEW, "http", "#token=");

        assertInvalidToken(confirm(raw, "An0ther-Passw0rd"), raw);           // 재사용 불가
        assertThat(tokenVersion(id)).isEqualTo(1L);
    }

    @Test
    void resettingToTheSamePasswordIsAllowed() {
        String email = "x4-same@example.com";
        long id = signup(email);
        String hashBefore = (String) user(id).get("password_hash");
        String raw = CODEC.newRawToken();
        activeToken(id, raw);

        assertThat(confirm(raw, OLD).status()).isEqualTo(204);

        String hashAfter = (String) user(id).get("password_hash");
        assertThat(hashAfter).isNotEqualTo(hashBefore);                      // 새 BCrypt 해시(새 salt)
        assertThat(BCRYPT.matches(OLD, hashAfter)).isTrue();
        assertThat(tokenVersion(id)).isEqualTo(1L);
        assertThat(login(email, OLD).status()).isEqualTo(200);
    }

    @Test
    void anAlreadyVerifiedTimeIsKeptAndOtherTokensAndHistoryAreUntouched() {
        String email = "x4-verified@example.com";
        AccountMail signupMail = signupVerificationMail(email);
        long id = userId(email);
        Instant verifiedAt = NOW.minus(Duration.ofDays(3));
        jdbcTemplate.update("UPDATE users SET email_verified_at = ? WHERE id = ?", Timestamp.from(verifiedAt), id);
        String raw = CODEC.newRawToken();
        long reset = activeToken(id, raw);
        Instant earlier = NOW.minus(Duration.ofMinutes(50));
        long used = insertToken(id, AccountTokenPurpose.PASSWORD_RESET, CODEC.newRawToken(), earlier, earlier.plusSeconds(900),
                earlier.plusSeconds(30), null);
        long revoked = insertToken(id, AccountTokenPurpose.PASSWORD_RESET, CODEC.newRawToken(), earlier, earlier.plusSeconds(900),
                null, earlier.plusSeconds(40));
        long verification = signupMail.tokenId();                           // X5: 회원가입이 발급한 활성 이메일 인증 토큰
        Map<String, Object> usedBefore = tokenRow(used);
        Map<String, Object> revokedBefore = tokenRow(revoked);
        Map<String, Object> verificationBefore = tokenRow(verification);

        assertThat(confirm(raw, NEW).status()).isEqualTo(204);

        assertThat(((Timestamp) user(id).get("email_verified_at")).toInstant()).isEqualTo(verifiedAt);   // 덮어쓰지 않음
        assertThat(tokenVersion(id)).isEqualTo(1L);                          // 인증 때문에 더 올리지 않음
        assertThat(tokenRow(reset).get("used_at")).isNotNull();
        assertThat(tokenRow(used)).isEqualTo(usedBefore);
        assertThat(tokenRow(revoked)).isEqualTo(revokedBefore);
        assertThat(tokenRow(verification)).isEqualTo(verificationBefore);    // 이메일 인증 토큰은 그대로
    }

    // ------------------------------------------------------------------ INVALID_TOKEN

    @Test
    void unknownForgedMalformedWrongPurposeAndDeletedUserTokensAreTheSameInvalidToken() {
        AccountMail signupMail = signupVerificationMail("x4-invalid-a@example.com");   // X5: 회원가입이 발급한 활성 이메일 인증 토큰
        long id = userId("x4-invalid-a@example.com");
        String verificationRaw = tokenFrom(signupMail);
        long verification = signupMail.tokenId();
        long gone = signup("x4-invalid-gone@example.com");
        String goneRaw = CODEC.newRawToken();
        activeToken(gone, goneRaw);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", gone);          // 사용자 삭제(토큰은 CASCADE)
        Map<String, Object> before = user(id);

        String unknown = CODEC.newRawToken();
        for (String bad : List.of(unknown, "abc", "+" + unknown.substring(1), verificationRaw, goneRaw)) {
            assertInvalidToken(confirm(bad, NEW), bad);
        }

        assertThat(user(id)).isEqualTo(before);
        assertThat(tokenRow(verification).get("used_at")).isNull();           // 목적이 다르면 소비하지 않는다
        assertThat(capturedMail.sent()).isEmpty();
    }

    @Test
    void expiredAtTheExactExpiryUsedAndRevokedTokensAreInvalidAndAValidOneAtTheBoundaryWorks() {
        long atExpiry = signup("x4-exp-now@example.com");
        long past = signup("x4-exp-past@example.com");
        long used = signup("x4-used@example.com");
        long revoked = signup("x4-revoked@example.com");
        long valid = signup("x4-boundary@example.com");
        String rawAtExpiry = CODEC.newRawToken();
        String rawPast = CODEC.newRawToken();
        String rawUsed = CODEC.newRawToken();
        String rawRevoked = CODEC.newRawToken();
        String rawValid = CODEC.newRawToken();
        Instant created = NOW.minus(Duration.ofMinutes(15));
        insertToken(atExpiry, AccountTokenPurpose.PASSWORD_RESET, rawAtExpiry, created, NOW, null, null);   // 만료 시각 = 지금
        insertToken(past, AccountTokenPurpose.PASSWORD_RESET, rawPast, created.minusSeconds(1), NOW.minusSeconds(1), null, null);
        insertToken(used, AccountTokenPurpose.PASSWORD_RESET, rawUsed, created, NOW.plusSeconds(60), NOW.minusSeconds(10), null);
        insertToken(revoked, AccountTokenPurpose.PASSWORD_RESET, rawRevoked, created, NOW.plusSeconds(60), null,
                NOW.minusSeconds(10));
        long validId = insertToken(valid, AccountTokenPurpose.PASSWORD_RESET, rawValid, created, NOW.plusNanos(1_000), null, null);

        for (String raw : List.of(rawAtExpiry, rawPast, rawUsed, rawRevoked)) {
            assertInvalidToken(confirm(raw, NEW), raw);
        }
        for (long u : new long[] {atExpiry, past, used, revoked}) {
            assertThat(tokenVersion(u)).isZero();
        }

        assertThat(confirm(rawValid, NEW).status()).isEqualTo(204);         // 만료 1마이크로초 전
        assertThat(tokenRow(validId).get("used_at")).isNotNull();
        assertThat(tokenVersion(valid)).isEqualTo(1L);
    }

    @Test
    void aTokenWithSurroundingWhitespaceIsNotTrimmed() {
        long id = signup("x4-trim@example.com");
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(id, raw);

        assertInvalidToken(confirm(" " + raw, NEW), raw);
        assertInvalidToken(confirm(raw + " ", NEW), raw);
        assertThat(tokenRow(tokenId).get("used_at")).isNull();

        assertThat(confirm(raw, NEW).status()).isEqualTo(204);
    }

    // ------------------------------------------------------------------ INVALID_REQUEST

    @Test
    void nullEmptyBlankAndOverlongTokensAreInvalidRequestOnTheTokenField() {
        long id = signup("x4-token-format@example.com");
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(id, raw);

        Res missing = postJson(PATH, json("newPassword", NEW));
        Res empty = confirm("", NEW);
        Res blank = confirm("   ", NEW);
        Res overlong = confirm("x".repeat(257), NEW);

        for (Res r : List.of(missing, empty, blank, overlong)) {
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(r.json().get("errors").findValuesAsString("field")).containsExactly("token");
        }
        assertThat(overlong.json().get("errors").get(0).get("message").asString()).isEqualTo("인증 토큰은 256자 이하로 입력해 주세요.");
        assertThat(overlong.body()).doesNotContain("x".repeat(20));
        assertThat(tokenRow(tokenId).get("used_at")).isNull();
        assertThat(tokenVersion(id)).isZero();
    }

    @Test
    void invalidNewPasswordAndUnknownFieldsAre400AndDoNotConsumeTheToken() {
        long id = signup("x4-pw-format@example.com");
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(id, raw);

        Res tooShort = confirm(raw, "short");
        assertThat(tooShort.status()).isEqualTo(400);
        assertThat(tooShort.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(tooShort.json().get("errors").findValuesAsString("message")).containsExactly("새 비밀번호는 8자 이상으로 입력해 주세요.");
        assertThat(tooShort.body()).doesNotContain(raw);

        Res korean = confirm(raw, "새비밀번호입니다");
        assertThat(korean.status()).isEqualTo(400);
        assertThat(korean.body()).doesNotContain("새비밀번호입니다");

        Res unknown = postJson(PATH, json("token", raw, "newPassword", NEW, "userId", 1));
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");

        assertThat(tokenRow(tokenId).get("used_at")).isNull();
        assertThat(tokenVersion(id)).isZero();
        assertThat(confirm(raw, NEW).status()).isEqualTo(204);               // 토큰은 그대로 쓸 수 있었다
    }

    // ------------------------------------------------------------------ 금융 업무 상태 보호

    private Map<String, Object> financialState(long userId) {
        return jdbcTemplate.queryForMap("""
                SELECT u.ledger_version, u.analysis_version,
                       (SELECT version FROM financial_profiles p WHERE p.user_id = u.id) AS profile_version,
                       (SELECT count(*) FROM financial_profiles) AS profiles,
                       (SELECT count(*) FROM transactions) AS transactions,
                       (SELECT count(*) FROM import_batches) AS imports,
                       (SELECT count(*) FROM idempotency_keys) AS idempotency,
                       (SELECT count(*) FROM monthly_pattern_snapshots) AS snapshots,
                       (SELECT count(*) FROM alerts) AS alerts,
                       (SELECT count(*) FROM outbox_events) AS outbox,
                       (SELECT count(*) FROM processed_events) AS processed,
                       (SELECT count(*) FROM outbox_recoveries) AS recoveries
                FROM users u WHERE u.id = ?
                """, userId);
    }

    private List<Map<String, Object>> financialRows(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, version, amount_krw, description, deleted_at FROM transactions WHERE user_id = ? ORDER BY id
                """, userId);
    }

    @Test
    void financialDataAnalysisVersionsAndOutboxAreUnchanged() {
        String email = "x4-finance@example.com";
        String jwt = signupVerifiedAndLogin(email, OLD);   // X6: 금융 API 사용 준비
        Res profile = putJson("/api/v1/me/financial-profile", json("currentBalance", 5_000_000, "balanceAsOf", "2019-10-01",
                "payCycle", "MONTHLY", "payAmount", 3_000_000, "payday", 25), "Authorization", bearer(jwt));
        assertThat(profile.status()).isEqualTo(201);
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                "Authorization", bearer(jwt), "Idempotency-Key", "x4-reset-key-1");
        assertThat(created.status()).isEqualTo(201);
        long id = userId(email);
        Map<String, Object> before = financialState(id);
        List<Map<String, Object>> rowsBefore = financialRows(id);
        assertThat(((Number) before.get("ledger_version")).longValue()).isPositive();
        assertThat(((Number) before.get("outbox")).longValue()).isPositive();
        String raw = CODEC.newRawToken();
        activeToken(id, raw);

        assertThat(confirm(raw, NEW).status()).isEqualTo(204);

        assertThat(financialState(id)).isEqualTo(before);                    // 버전·건수 비교
        assertThat(financialRows(id)).isEqualTo(rowsBefore);                 // 거래 행 내용 비교
        assertThat(tokenVersion(id)).isEqualTo(1L);
    }
}
