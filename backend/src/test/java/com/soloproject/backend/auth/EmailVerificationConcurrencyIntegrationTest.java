package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.user.UserRepository;

/**
 * 동시성·원자성 통합 테스트 (PX X5, SPEC §10.1·§10.2·§10.4 R12·R13, AGENTS §9.5, 2026-12-11 결정 3·4): 각 요청은 실제 별도 트랜잭션이고
 * (@Transactional 롤백 방식 아님), 경쟁 시점은 테스트 전용 Mockito spy의 latch·barrier로만 맞춘다(sleep 없음, 운영 코드에 제어 수단 없음).
 * <ul>
 *   <li>같은 사용자 재요청 5건 동시 → users 잠금으로 직렬화되어 202 1건·429 4건, 토큰 2개(회원가입+1)·활성 1개·메일 1통</li>
 *   <li>같은 토큰 동시 확인 2건 → 204 1건·INVALID_TOKEN 1건, email_verified_at 1회</li>
 *   <li>재요청과 확인: 재요청이 먼저 커밋하면 진행 중이던 이전 토큰 확인은 INVALID_TOKEN, 확인이 먼저면 재요청은 204(이미 인증)</li>
 *   <li>X4 재설정 확인과 X5 확인: 동시·양방향 모두 둘 다 204, 처음 email_verified_at 유지, token_version은 X4로만 +1</li>
 *   <li>소비 뒤 인증 시각 갱신 실패·재요청 발급 실패 → 500, 토큰·사용자 롤백, 메일 없음</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
class EmailVerificationConcurrencyIntegrationTest extends HttpApiTest {

    private static final Instant T0 = Instant.parse("2026-12-11T04:00:00Z");
    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String CONFIRM = "/api/v1/auth/email-verification/confirm";
    private static final String RESET_CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String PASSWORD = "Passw0rd!x5race";
    private static final Pattern LINK_TOKEN = Pattern.compile("/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @Autowired private MutableClock clock;
    @MockitoSpyBean private AccountLockTimeout lockTimeout;
    @MockitoSpyBean private UserRepository userRepository;
    @MockitoSpyBean private AccountTokenRepository accountTokenRepository;

    private final CountDownLatch release = new CountDownLatch(1);

    private AccountLockTimeout lockSpy() {
        return AopTestUtils.getUltimateTargetObject(lockTimeout);
    }

    private UserRepository usersSpy() {
        return userRepository;
    }

    private AccountTokenRepository tokensSpy() {
        return AopTestUtils.getUltimateTargetObject(accountTokenRepository);
    }

    @BeforeEach
    void prepare() {
        reset(lockSpy(), usersSpy(), tokensSpy());
        clock.set(T0);
    }

    @AfterEach
    void releaseBlocked() {
        release.countDown();
        reset(lockSpy(), usersSpy(), tokensSpy());
    }

    // ------------------------------------------------------------------ 도우미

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

    private Res resend(String jwt) {
        return postJson(REQUEST, "", "Authorization", bearer(jwt));
    }

    private Res confirm(String raw) {
        return postJson(CONFIRM, json("token", raw));
    }

    private List<Map<String, Object>> verificationTokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, used_at, revoked_at FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION' ORDER BY id
                """, userId);
    }

    private Map<String, Object> user(long id) {
        return jdbcTemplate.queryForMap("SELECT password_hash, token_version, email_verified_at FROM users WHERE id = ?", id);
    }

    private Instant verifiedAt(long id) {
        Timestamp t = (Timestamp) user(id).get("email_verified_at");
        return t == null ? null : t.toInstant();
    }

    private long tokenVersion(long id) {
        return ((Number) user(id).get("token_version")).longValue();
    }

    private Map<String, Object> token(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    private String insertResetToken(long userId) {
        String raw = CODEC.newRawToken();
        jdbcTemplate.update("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?)
                """, userId, AccountTokenCodec.hash(raw), Timestamp.from(clock.instant()), Timestamp.from(clock.instant().plusSeconds(900)));
        return raw;
    }

    private Res resetConfirm(String raw) {
        return postJson(RESET_CONFIRM, json("token", raw, "newPassword", "N3w-Passw0rd!x5"));
    }

    private static void assertInvalidToken(Res r) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    // ------------------------------------------------------------------ 같은 사용자·같은 토큰

    @Test
    void fiveConcurrentResendsIssueOneTokenAndTheRestAreLimited() throws Exception {
        Account a = signup("x5-race-resend@example.com");
        clock.set(T0.plusSeconds(61));
        CyclicBarrier allArrived = new CyclicBarrier(5);
        doAnswer(inv -> {
            allArrived.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).run(eq(EmailVerificationService.REQUEST_OPERATION), any());
        capturedMail.expect(1);

        List<Res> results = concurrently(5, i -> resend(a.jwt()));

        assertThat(allArrived.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(202, 429, 429, 429, 429);
        results.stream().filter(r -> r.status() == 429).forEach(r -> assertThat(r.header("Retry-After")).isEqualTo("60"));
        List<Map<String, Object>> rows = verificationTokens(a.id());
        assertThat(rows).hasSize(2);                                          // 회원가입 + 재요청 1건 (users 잠금으로 직렬화)
        assertThat(rows.stream().filter(r -> r.get("used_at") == null && r.get("revoked_at") == null)).hasSize(1);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
    }

    @Test
    void twoConcurrentConfirmsOfTheSameTokenYieldOne204AndOneInvalidToken() throws Exception {
        Account a = signup("x5-race-confirm@example.com");
        clock.set(T0.plusSeconds(5));
        CyclicBarrier bothArrived = new CyclicBarrier(2);
        doAnswer(inv -> {
            bothArrived.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(eq(EmailVerificationService.CONFIRM_OPERATION), any());

        List<Res> results = concurrently(2, i -> confirm(a.raw()));

        assertThat(bothArrived.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(204, 400);
        assertInvalidToken(results.stream().filter(r -> r.status() == 400).findFirst().orElseThrow());
        assertThat(verifiedAt(a.id())).isEqualTo(T0.plusSeconds(5));
        assertThat(token(a.tokenId()).get("used_at")).isNotNull();
        assertThat(tokenVersion(a.id())).isZero();
        assertThat(capturedMail.sent()).isEmpty();
    }

    // ------------------------------------------------------------------ 재요청과 확인

    @Test
    void aResendThatCommitsFirstMakesTheInFlightConfirmOfTheOldTokenInvalid() throws Exception {
        Account a = signup("x5-race-resend-first@example.com");
        clock.set(T0.plusSeconds(60));
        CountDownLatch confirmWaiting = new CountDownLatch(1);
        doAnswer(inv -> {
            confirmWaiting.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(eq(EmailVerificationService.CONFIRM_OPERATION), any());

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(() -> confirm(a.raw()));
        assertThat(confirmWaiting.await(30, TimeUnit.SECONDS)).isTrue();   // 형식 확인 통과, 트랜잭션 전
        capturedMail.expect(1);
        assertThat(resend(a.jwt()).status()).isEqualTo(202);                 // 이전 토큰 폐기
        assertThat(token(a.tokenId()).get("revoked_at")).isNotNull();
        release.countDown();

        assertInvalidToken(racing.get(30, TimeUnit.SECONDS));
        assertThat(token(a.tokenId()).get("used_at")).isNull();
        assertThat(verifiedAt(a.id())).isNull();
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(confirm(tokenFrom(capturedMail.sent().getFirst())).status()).isEqualTo(204);
    }

    @Test
    void aConfirmThatCommitsFirstMakesTheWaitingResendAnAlready204() throws Exception {
        Account a = signup("x5-race-confirm-first@example.com");
        clock.set(T0.plusSeconds(60));
        CountDownLatch resendWaiting = new CountDownLatch(1);
        doAnswer(inv -> {
            resendWaiting.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(lockSpy()).run(eq(EmailVerificationService.REQUEST_OPERATION), any());

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        CompletableFuture<Res> waiting = CompletableFuture.supplyAsync(() -> resend(a.jwt()));
        assertThat(resendWaiting.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(confirm(a.raw()).status()).isEqualTo(204);
        release.countDown();

        Res r = waiting.get(30, TimeUnit.SECONDS);
        assertThat(r.status()).isEqualTo(204);
        assertThat(r.body()).isEmpty();
        assertThat(verificationTokens(a.id())).hasSize(1);                   // 새 토큰 없음
        assertThat(token(a.tokenId()).get("revoked_at")).isNull();           // 사용 기록은 바꾸지 않는다
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();
    }

    // ------------------------------------------------------------------ X4 재설정 확인과 X5 확인

    @Test
    void concurrentX4ResetAndX5ConfirmBothSucceedAndOnlyX4IncrementsTheTokenVersion() throws Exception {
        Account a = signup("x5-race-x4@example.com");
        String resetRaw = insertResetToken(a.id());
        clock.set(T0.plusSeconds(10));
        CyclicBarrier bothArrived = new CyclicBarrier(2);
        doAnswer(inv -> {
            bothArrived.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(anyString(), any());
        capturedMail.expect(1);                                              // X4 성공 안내 메일

        List<Res> results = concurrently(2, i -> i == 0 ? resetConfirm(resetRaw) : confirm(a.raw()));

        assertThat(bothArrived.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactly(204, 204);
        assertThat(verifiedAt(a.id())).isEqualTo(T0.plusSeconds(10));
        assertThat(tokenVersion(a.id())).isEqualTo(1L);
        assertThat(token(a.tokenId()).get("used_at")).isNotNull();
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).extracting(AccountMail::subject).containsExactly(PasswordResetMails.SUCCESS_SUBJECT);
    }

    @Test
    void anX5ConfirmFirstKeepsItsTimeWhenTheX4ResetCommitsLater() throws Exception {
        Account a = signup("x5-race-x5-first@example.com");
        String resetRaw = insertResetToken(a.id());
        clock.set(T0.plusSeconds(10));
        assertThat(confirm(a.raw()).status()).isEqualTo(204);
        clock.set(T0.plusSeconds(20));
        capturedMail.expect(1);
        assertThat(resetConfirm(resetRaw).status()).isEqualTo(204);

        assertThat(verifiedAt(a.id())).isEqualTo(T0.plusSeconds(10));       // 처음 인증 시각 유지
        assertThat(tokenVersion(a.id())).isEqualTo(1L);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
    }

    @Test
    void anX4ResetFirstVerifiesTheEmailAndTheLaterX5ConfirmStillConsumesItsToken() throws Exception {
        Account a = signup("x5-race-x4-first@example.com");
        String resetRaw = insertResetToken(a.id());
        clock.set(T0.plusSeconds(10));
        capturedMail.expect(1);
        assertThat(resetConfirm(resetRaw).status()).isEqualTo(204);         // R13: 재설정 성공 = 인증 완료
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(token(a.tokenId()).get("revoked_at")).isNull();           // X4는 이메일 인증 토큰을 폐기하지 않는다
        clock.set(T0.plusSeconds(20));

        assertThat(confirm(a.raw()).status()).isEqualTo(204);                // 결정 4: 유효한 미사용 토큰은 소비

        assertThat(verifiedAt(a.id())).isEqualTo(T0.plusSeconds(10));
        assertThat(tokenVersion(a.id())).isEqualTo(1L);
        assertThat(token(a.tokenId()).get("used_at")).isNotNull();
    }

    // ------------------------------------------------------------------ 롤백

    @Test
    void aFailureAfterConsumingRollsBackTheTokenAndTheUser() throws Exception {
        Account a = signup("x5-race-rollback@example.com");
        Map<String, Object> before = user(a.id());
        doThrow(new DataAccessResourceFailureException("x5 injected verification update failure"))
                .when(usersSpy()).markEmailVerified(anyLong(), any());

        Res r = confirm(a.raw());

        assertThat(r.status()).isEqualTo(500);
        assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(r.body()).doesNotContain("injected", a.raw());
        assertThat(token(a.tokenId()).get("used_at")).isNull();               // 소비도 롤백
        assertThat(user(a.id())).isEqualTo(before);

        reset(usersSpy());
        assertThat(confirm(a.raw()).status()).isEqualTo(204);                // 같은 토큰으로 다시 확인 가능
    }

    @Test
    void aResendIssueFailureRollsBackTheRevocationAndSendsNoMail() throws Exception {
        Account a = signup("x5-race-issue-fail@example.com");
        clock.set(T0.plusSeconds(60));
        doThrow(new DataAccessResourceFailureException("x5 injected insert failure"))
                .when(tokensSpy()).insert(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION), anyString(), any(), any());

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        Res r = resend(a.jwt());

        assertThat(r.status()).isEqualTo(500);
        assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        List<Map<String, Object>> rows = verificationTokens(a.id());
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().get("revoked_at")).isNull();              // 이전 토큰 폐기도 롤백
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();

        reset(tokensSpy());
        assertThat(confirm(a.raw()).status()).isEqualTo(204);                // 기존 토큰은 그대로 유효
    }

    @Test
    void aMailFailureAfterAResendKeepsThe202AndTheNewToken() throws Exception {
        Account a = signup("x5-race-mail-fail@example.com");
        clock.set(T0.plusSeconds(60));
        capturedMail.behavior(mail -> {
            throw new IllegalStateException("x5 injected smtp failure");
        });

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        Res r = resend(a.jwt());

        assertThat(r.status()).isEqualTo(202);
        List<Map<String, Object>> rows = verificationTokens(a.id());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).get("revoked_at")).isNull();
        assertThat(capturedMail.awaitDelivered(2)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(clock.instant()).isEqualTo(T0.plus(Duration.ofSeconds(60)));
    }
}
