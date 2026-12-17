package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PX X3, API §9.2, SPEC §10.4 R10·§10.1·§10.2, AGENTS §9.5): {@code PUT /api/v1/me/password}.
 * <ul>
 *   <li>401(토큰 없음·위조), 204·본문 없음·새 토큰 없음, 현재 토큰 포함 기존 토큰 401, 이전 비밀번호 로그인 401·새 비밀번호 로그인 200,
 *       token_version 정확히 +1, 이메일 미인증 사용자 허용</li>
 *   <li>현재 비밀번호 불일치 400, 같은 비밀번호 400(newPassword), 형식 오류 400, 알 수 없는 필드 400 — 모두 아무것도 바뀌지 않음</li>
 *   <li>미사용 {@code PASSWORD_RESET} 토큰(만료됐어도) 폐기, 사용·폐기된 기록과 {@code EMAIL_VERIFICATION} 토큰은 그대로</li>
 *   <li>금융 데이터·분석 버전·Outbox 불변, 토큰 폐기 실패 주입 시 500·전체 롤백</li>
 * </ul>
 * 한 테스트의 실제 로그인 요청은 10회 이하(로그인 IP 한도 1분 10회)이고 요청 제한 수치·초기화 방식은 바꾸지 않는다. 증거에 비밀번호·해시·JWT를
 * 남기지 않도록 단언은 상태·코드·건수만 본다.
 */
class PasswordChangeIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/password";
    private static final String EMAIL = "x3@example.com";
    private static final String OLD = "Passw0rd!old";
    private static final String NEW = "N3w-Passw0rd!";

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

    private long userId() {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
    }

    private long tokenVersion() {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE email = ?", Long.class, EMAIL);
    }

    private String passwordHash() {
        return jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class, EMAIL);
    }

    private Res change(String token, String current, String next) {
        return putJson(PATH, json("currentPassword", current, "newPassword", next), "Authorization", bearer(token));
    }

    private Res login(String password) {
        return postJson("/api/v1/auth/login", signupJson(EMAIL, password));
    }

    private void assertUnchanged(String token, String hashBefore) {
        assertThat(tokenVersion()).isZero();
        assertThat(passwordHash()).isEqualTo(hashBefore);
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ 인증

    @Test
    void withoutOrWithAForgedTokenIs401AndNothingChanges() {
        String token = signupAndLogin(EMAIL, OLD);
        String hash = passwordHash();

        Res none = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW));
        Res forged = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW), "Authorization", bearer(token + "x"));

        for (Res r : new Res[] {none, forged}) {
            assertThat(r.status()).isEqualTo(401);
            assertThat(r.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        assertUnchanged(token, hash);
    }

    // ------------------------------------------------------------------ 성공

    @Test
    void changeReturns204AndInvalidatesEveryExistingTokenAndRequiresReLogin() {
        String first = signupAndLogin(EMAIL, OLD);                           // 로그인 1
        String second = login(OLD).json().get("accessToken").asString();     // 로그인 2 (다른 기기)
        String hashBefore = passwordHash();

        Res res = change(first, OLD, NEW);

        assertThat(res.status()).isEqualTo(204);
        assertThat(res.body()).isEmpty();                                    // 새 JWT를 주지 않는다
        assertThat(tokenVersion()).isEqualTo(1L);                            // 정확히 +1
        assertThat(passwordHash()).isNotEqualTo(hashBefore).startsWith("$2");
        for (String old : new String[] {first, second}) {
            Res me = get("/api/v1/me", "Authorization", bearer(old));
            assertThat(me.status()).isEqualTo(401);
            assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        Res oldLogin = login(OLD);                                           // 로그인 3
        assertThat(oldLogin.status()).isEqualTo(401);
        assertThat(oldLogin.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        Res newLogin = login(NEW);                                           // 로그인 4
        assertThat(newLogin.status()).isEqualTo(200);
        assertThat(get("/api/v1/me", "Authorization", bearer(newLogin.json().get("accessToken").asString())).status())
                .isEqualTo(200);
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    @Test
    void anEmailUnverifiedUserCanChangeThePassword() {
        String token = signupAndLogin(EMAIL, OLD);
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at IS NULL FROM users WHERE email = ?", Boolean.class,
                EMAIL)).isTrue();

        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    /** 이전 정책(한글·20자 초과)으로 만든 비밀번호도 현재 비밀번호로 쓸 수 있다(로그인과 같은 입력 계약) */
    @Test
    void aLegacyPolicyPasswordCanBeTheCurrentPassword() {
        String legacy = "가".repeat(24);
        String token = signupAndLogin(EMAIL, OLD);
        jdbcTemplate.update("UPDATE users SET password_hash = ? WHERE email = ?",
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(
                        com.soloproject.backend.global.config.SecurityConfig.BCRYPT_STRENGTH).encode(legacy), EMAIL);

        assertThat(change(token, legacy, NEW).status()).isEqualTo(204);
        assertThat(login(NEW).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ 실패: 아무것도 바뀌지 않음

    @Test
    void wrongCurrentPasswordIs400CurrentPasswordMismatch() {
        String token = signupAndLogin(EMAIL, OLD);
        String hash = passwordHash();

        Res res = change(token, "Wrong-pass-1", NEW);

        assertThat(res.status()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
        assertThat(res.json().get("message").asString()).isEqualTo("현재 비밀번호가 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(res.json().has("errors")).isFalse();
        assertThat(res.body()).doesNotContain("Wrong-pass-1", NEW, "$2");
        assertUnchanged(token, hash);
    }

    @Test
    void sameNewPasswordIs400OnNewPassword() {
        String token = signupAndLogin(EMAIL, OLD);
        String hash = passwordHash();

        Res res = change(token, OLD, OLD);

        assertThat(res.status()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(res.json().get("message").asString()).isEqualTo("현재 비밀번호와 다른 비밀번호를 입력해 주세요.");
        assertThat(res.json().get("errors")).hasSize(1);
        assertThat(res.json().get("errors").get(0).get("field").asString()).isEqualTo("newPassword");
        assertThat(res.json().get("errors").get(0).get("reason").asString()).isEqualTo("must differ from the current password");
        assertThat(res.body()).doesNotContain(OLD);
        assertUnchanged(token, hash);
    }

    @Test
    void invalidNewPasswordFormatAndMissingCurrentPasswordAre400() {
        String token = signupAndLogin(EMAIL, OLD);
        String hash = passwordHash();

        Res tooShort = change(token, OLD, "short");
        assertThat(tooShort.status()).isEqualTo(400);
        assertThat(tooShort.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(tooShort.json().get("errors").findValuesAsString("field")).containsExactly("newPassword");
        assertThat(tooShort.json().get("errors").findValuesAsString("message")).containsExactly("새 비밀번호는 8자 이상으로 입력해 주세요.");

        Res korean = change(token, OLD, "새비밀번호입니다");
        assertThat(korean.status()).isEqualTo(400);
        assertThat(korean.json().get("errors").findValuesAsString("message")).contains("새 비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.");
        assertThat(korean.body()).doesNotContain("새비밀번호입니다");

        Res missing = putJson(PATH, json("newPassword", NEW), "Authorization", bearer(token));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).containsExactly("currentPassword");
        assertThat(missing.json().get("errors").findValuesAsString("message")).containsExactly("현재 비밀번호를 입력해 주세요.");

        assertUnchanged(token, hash);
    }

    @Test
    void unknownFieldsLikeUserIdAreRejected() {
        String token = signupAndLogin(EMAIL, OLD);
        String hash = passwordHash();

        Res res = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW, "userId", 999), "Authorization", bearer(token));

        assertThat(res.status()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(res.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");
        assertThat(res.json().get("errors").get(0).get("reason").asString()).isEqualTo("unknown or not allowed field");
        assertUnchanged(token, hash);
    }

    // ------------------------------------------------------------------ 재설정 토큰 폐기

    private long insertToken(long userId, AccountTokenPurpose purpose, String hashChar, Instant created, Instant expires,
                             Instant used, Instant revoked) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, purpose.name(), hashChar.repeat(64), Timestamp.from(created), Timestamp.from(expires),
                used == null ? null : Timestamp.from(used), revoked == null ? null : Timestamp.from(revoked));
    }

    private Map<String, Object> tokenRow(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    @Test
    void unusedResetTokenIsRevokedWhileUsedRevokedAndVerificationTokensAreKept() {
        String token = signupAndLogin(EMAIL, OLD);
        long userId = userId();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant earlier = now.minus(1, ChronoUnit.HOURS);
        long activeReset = insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, "a", now.minusSeconds(60),
                now.plus(10, ChronoUnit.MINUTES), null, null);
        long usedReset = insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, "b", earlier, earlier.plusSeconds(900),
                earlier.plusSeconds(30), null);
        long revokedReset = insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, "c", earlier, earlier.plusSeconds(900),
                null, earlier.plusSeconds(40));
        // X5(2026-12-11): 회원가입이 이미 활성 EMAIL_VERIFICATION 토큰 1개를 발급한다. 직접 INSERT하면 uq_account_tokens_active 위반이므로 그 토큰을 쓴다
        long verification = jdbcTemplate.queryForObject(
                "SELECT id FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION'", Long.class, userId);
        Map<String, Object> usedBefore = tokenRow(usedReset);
        Map<String, Object> revokedBefore = tokenRow(revokedReset);
        Map<String, Object> verificationBefore = tokenRow(verification);

        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);

        assertThat(tokenRow(activeReset).get("revoked_at")).isNotNull();
        assertThat(tokenRow(activeReset).get("used_at")).isNull();
        assertThat(tokenRow(usedReset)).isEqualTo(usedBefore);
        assertThat(tokenRow(revokedReset)).isEqualTo(revokedBefore);
        assertThat(tokenRow(verification)).isEqualTo(verificationBefore);     // 이메일 인증 토큰은 그대로
        // 전체 4행 = 직접 넣은 재설정 3 + 회원가입 인증 1 (X5 이전: 재설정 3 + 직접 넣은 인증 1). 행 추가·삭제 없음
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE purpose = 'PASSWORD_RESET'", Integer.class))
                .isEqualTo(3);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE purpose = 'EMAIL_VERIFICATION'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM account_tokens WHERE purpose = 'PASSWORD_RESET' AND used_at IS NULL AND revoked_at IS NULL
                """, Integer.class)).isZero();                                // 활성 재설정 토큰 없음
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM account_tokens WHERE purpose = 'EMAIL_VERIFICATION' AND used_at IS NULL AND revoked_at IS NULL
                """, Integer.class)).isEqualTo(1);                           // 인증 토큰은 활성 그대로
    }

    @Test
    void anExpiredButUnusedResetTokenIsAlsoRevoked() {
        String token = signupAndLogin(EMAIL, OLD);
        Instant earlier = Instant.now().truncatedTo(ChronoUnit.MICROS).minus(2, ChronoUnit.HOURS);
        long expired = insertToken(userId(), AccountTokenPurpose.PASSWORD_RESET, "e", earlier, earlier.plusSeconds(900), null, null);

        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);

        assertThat(tokenRow(expired).get("revoked_at")).isNotNull();
        assertThat(tokenRow(expired).get("used_at")).isNull();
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

    @Test
    void financialDataAnalysisVersionsAndOutboxAreUnchanged() {
        String token = signupVerifiedAndLogin(EMAIL, OLD);   // X6: 금융 API 사용 준비
        Res profile = putJson("/api/v1/me/financial-profile", json("currentBalance", 5_000_000, "balanceAsOf", "2019-10-01",
                "payCycle", "MONTHLY", "payAmount", 3_000_000, "payday", 25), "Authorization", bearer(token));
        assertThat(profile.status()).isEqualTo(201);
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "현금",
                "amount", 1000, "txType", "EXPENSE", "category", "Groceries"),
                "Authorization", bearer(token), "Idempotency-Key", "x3-password-key-1");
        assertThat(created.status()).isEqualTo(201);
        long userId = userId();
        Map<String, Object> before = financialState(userId);
        assertThat(((Number) before.get("ledger_version")).longValue()).isPositive();
        assertThat(((Number) before.get("outbox")).longValue()).isPositive();

        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);

        assertThat(financialState(userId)).isEqualTo(before);                // 분석 이벤트·금융 데이터 변화 없음
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    // ------------------------------------------------------------------ 롤백

    @Test
    void revokeFailureIs500AndRollsBackHashVersionAndTokens() {
        String token = signupAndLogin(EMAIL, OLD);
        long userId = userId();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long activeReset = insertToken(userId, AccountTokenPurpose.PASSWORD_RESET, "f", now.minusSeconds(60),
                now.plus(10, ChronoUnit.MINUTES), null, null);
        // X5(2026-12-11): 회원가입이 발급한 활성 EMAIL_VERIFICATION 토큰을 쓴다(직접 INSERT는 uq_account_tokens_active 위반)
        long verification = jdbcTemplate.queryForObject(
                "SELECT id FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION'", Long.class, userId);
        String hash = passwordHash();
        doThrow(new DataAccessResourceFailureException("x3 injected revoke failure"))
                .when(spy()).revokeActive(anyLong(), eq(AccountTokenPurpose.PASSWORD_RESET), org.mockito.ArgumentMatchers.any());

        Res res = change(token, OLD, NEW);

        assertThat(res.status()).isEqualTo(500);
        assertThat(res.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(res.body()).doesNotContain("x3 injected", "revoke", "account_tokens", "Exception");
        assertThat(passwordHash()).isEqualTo(hash);                          // 해시 롤백
        assertThat(tokenVersion()).isZero();                                 // 버전 롤백
        assertThat(tokenRow(activeReset).get("revoked_at")).isNull();
        assertThat(tokenRow(verification).get("revoked_at")).isNull();
        assertThat(tokenRow(verification).get("used_at")).isNull();
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);

        reset(spy());
        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);         // 다음 요청은 정상 (일치로 예약도 되돌려짐)
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(tokenRow(activeReset).get("revoked_at")).isNotNull();
        assertThat(tokenRow(verification).get("revoked_at")).isNull();
    }
}
