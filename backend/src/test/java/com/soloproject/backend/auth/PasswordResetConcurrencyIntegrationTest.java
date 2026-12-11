package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.user.UserRepository;

/**
 * 동시성·원자성 통합 테스트 (PX X4, SPEC §10.1·§10.2·§10.4, AGENTS §9.5 로그인 경쟁·토큰·메일): 각 요청은 실제 별도 트랜잭션이고
 * (@Transactional 롤백 방식 아님), 경쟁 시점은 테스트 전용 Mockito spy의 latch·barrier로만 맞춘다(sleep에 기대지 않음, 운영 코드에 제어 수단 없음).
 * <ul>
 *   <li>같은 토큰 동시 확인 → 204 1건·INVALID_TOKEN 1건, token_version +1</li>
 *   <li>같은 계정 동시 요청 5건 → 모두 202, 발급 3건(계정 한도)·활성 토큰 1개</li>
 *   <li>재발급과 확인: 재발급이 먼저면 확인은 INVALID_TOKEN(폐기된 토큰 소비 불가), 확인이 먼저면 재발급은 새 토큰</li>
 *   <li>X3 비밀번호 변경과 재설정: 변경이 먼저면 재설정 INVALID_TOKEN, 재설정이 먼저면 이미 BCrypt를 통과한 변경은 409, 재설정 뒤 시작한
 *       변경은 이전 JWT라 401</li>
 *   <li>재설정 전에 BCrypt 검증을 시작한 로그인의 토큰은 401, 모든 기기 로그아웃과 재설정은 둘 다 204·+2, 확인 중 사용자 삭제는 INVALID_TOKEN</li>
 *   <li>소비 뒤 사용자 갱신 실패·다른 토큰 폐기 실패 → 500, 토큰·해시·token_version·email_verified_at 모두 롤백, 메일 없음</li>
 *   <li>성공 안내 메일 발송 실패에도 204와 커밋 유지</li>
 * </ul>
 * 한 테스트의 재설정 요청은 5회, 확인은 10회, 로그인은 10회 이하다.
 */
class PasswordResetConcurrencyIntegrationTest extends HttpApiTest {

    private static final String REQUEST = "/api/v1/auth/password-reset/request";
    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String EMAIL = "x4-race@example.com";
    private static final String OLD = "Passw0rd!x4race";
    private static final String NEW_RESET = "N3w-Reset!x4";
    private static final String NEW_CHANGE = "N3w-Change!x4";
    private static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);
    private static final AccountTokenCodec CODEC = new AccountTokenCodec();

    @MockitoSpyBean private PasswordEncoder passwordEncoder;
    @MockitoSpyBean private AccountLockTimeout lockTimeout;
    @MockitoSpyBean private UserRepository userRepository;
    @MockitoSpyBean private AccountTokenRepository accountTokenRepository;

    private final CountDownLatch release = new CountDownLatch(1);

    private PasswordEncoder encoderSpy() {
        return AopTestUtils.getUltimateTargetObject(passwordEncoder);
    }

    private AccountLockTimeout lockSpy() {
        return AopTestUtils.getUltimateTargetObject(lockTimeout);
    }

    /** 리포지토리 프록시 자체가 spy다(X2 LoginRateLimitIntegrationTest와 같이 필드에 직접 스텁) */
    private UserRepository usersSpy() {
        return userRepository;
    }

    private AccountTokenRepository tokensSpy() {
        return AopTestUtils.getUltimateTargetObject(accountTokenRepository);
    }

    @BeforeEach
    void resetSpies() {
        reset(encoderSpy(), lockSpy(), usersSpy(), tokensSpy());
    }

    @AfterEach
    void releaseBlocked() {
        release.countDown();   // 실패해도 멈춘 요청 스레드를 남기지 않는다
        reset(encoderSpy(), lockSpy(), usersSpy(), tokensSpy());
    }

    // ------------------------------------------------------------------ 도우미

    /**
     * 기반 도우미 + X5 회원가입 인증 메일 격리: X5부터 회원가입은 이메일 인증 메일 1통을 보낸다. 그 메일이 도착할 때까지 기다려 확인하고 캡처를
     * 비우므로, 이 클래스의 메일 건수 검증은 재설정 관련 메일만 센다({@link EmailVerificationSignupIntegrationTest#awaitSignupMailThenClear}).
     */
    @Override
    protected String signupAndLogin(String email, String password) {
        String jwt = super.signupAndLogin(email, password);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jwt;
    }

    private long userId() {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
    }

    private Map<String, Object> userState() {
        return jdbcTemplate.queryForMap("SELECT password_hash, token_version, email_verified_at FROM users WHERE email = ?", EMAIL);
    }

    private long tokenVersion() {
        return ((Number) userState().get("token_version")).longValue();
    }

    private String passwordHash() {
        return (String) userState().get("password_hash");
    }

    private long activeToken(long userId, String raw) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?) RETURNING id
                """, Long.class, userId, AccountTokenCodec.hash(raw), Timestamp.from(now.minusSeconds(60)),
                Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
    }

    private Map<String, Object> tokenRow(long id) {
        return jdbcTemplate.queryForMap("SELECT used_at, revoked_at FROM account_tokens WHERE id = ?", id);
    }

    private List<Map<String, Object>> resetTokens(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT id, used_at, revoked_at FROM account_tokens WHERE user_id = ? AND purpose = 'PASSWORD_RESET' ORDER BY id
                """, userId);
    }

    private Res confirm(String raw, String newPassword) {
        return postJson(CONFIRM, json("token", raw, "newPassword", newPassword));
    }

    private Res login(String password) {
        return postJson("/api/v1/auth/login", signupJson(EMAIL, password));
    }

    private static long verClaim(String jwt) {
        String payload = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
        return JSON.readTree(payload).get("ver").asLong();
    }

    private static void assertInvalidToken(Res r) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    /** {@code encode(raw)}가 불리면 알리고 release까지 멈춘다(그 요청은 BCrypt 검증·사전 조회를 마친 상태) */
    private CountDownLatch blockEncodeOf(String raw) {
        CountDownLatch reached = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean();
        doAnswer(inv -> {
            if (once.compareAndSet(false, true)) {
                reached.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return inv.callRealMethod();
        }).when(encoderSpy()).encode(eq(raw));
        return reached;
    }

    // ------------------------------------------------------------------ 같은 토큰·같은 계정

    @Test
    void twoConfirmsOfTheSameTokenYieldOne204AndOneInvalidTokenAndOneIncrement() {
        signupAndLogin(EMAIL, OLD);
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(userId(), raw);
        CyclicBarrier bothPassedPrecheck = new CyclicBarrier(2);
        doAnswer(inv -> {
            bothPassedPrecheck.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(encoderSpy()).encode(any());

        List<Res> results = concurrently(2, i -> confirm(raw, i == 0 ? "N3w-Reset!A1" : "N3w-Reset!B2"));

        assertThat(bothPassedPrecheck.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(204, 400);
        assertInvalidToken(results.stream().filter(r -> r.status() == 400).findFirst().orElseThrow());
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(BCRYPT.matches("N3w-Reset!A1", passwordHash()) ^ BCRYPT.matches("N3w-Reset!B2", passwordHash())).isTrue();
        assertThat(tokenRow(tokenId).get("used_at")).isNotNull();
    }

    @Test
    void concurrentRequestsForOneAccountIssueAtMostThreeTokensAndOneActive() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        CyclicBarrier allArrived = new CyclicBarrier(5);
        doAnswer(inv -> {
            allArrived.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());
        capturedMail.expect(3);

        List<Res> results = concurrently(5, i -> postJson(REQUEST, json("email", EMAIL)));

        assertThat(allArrived.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsOnly(202);
        assertThat(results).extracting(Res::body).containsOnly(results.getFirst().body());
        List<Map<String, Object>> rows = resetTokens(id);
        assertThat(rows).hasSize(3);                                          // users 잠금으로 직렬화된 계정 한도
        assertThat(rows.stream().filter(r -> r.get("used_at") == null && r.get("revoked_at") == null)).hasSize(1);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(3);
    }

    // ------------------------------------------------------------------ 재발급과 확인

    @Test
    void aReissueThatCommitsFirstMakesTheInFlightConfirmInvalid() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = CODEC.newRawToken();
        long first = activeToken(id, raw);
        CountDownLatch inEncode = blockEncodeOf(NEW_RESET);

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(() -> confirm(raw, NEW_RESET));
        assertThat(inEncode.await(30, TimeUnit.SECONDS)).isTrue();           // 사전 조회 통과, BCrypt 중
        capturedMail.expect(1);
        assertThat(postJson(REQUEST, json("email", EMAIL)).status()).isEqualTo(202);   // 재발급: 이전 토큰 폐기
        assertThat(tokenRow(first).get("revoked_at")).isNotNull();
        release.countDown();

        assertInvalidToken(racing.get(30, TimeUnit.SECONDS));                // 폐기된 토큰은 소비하지 않는다
        assertThat(tokenRow(first).get("used_at")).isNull();
        assertThat(tokenVersion()).isZero();
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(resetTokens(id)).hasSize(2);
        assertThat(resetTokens(id).get(1).get("revoked_at")).isNull();       // 새 토큰은 활성
    }

    @Test
    void aConfirmThatCommitsFirstLeavesTheTokenUsedAndTheLaterReissueIssuesANewOne() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = CODEC.newRawToken();
        long first = activeToken(id, raw);
        CountDownLatch requestWaiting = new CountDownLatch(1);
        doAnswer(inv -> {
            requestWaiting.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());

        CompletableFuture<Res> reissue = CompletableFuture.supplyAsync(() -> postJson(REQUEST, json("email", EMAIL)));
        assertThat(requestWaiting.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(confirm(raw, NEW_RESET).status()).isEqualTo(204);
        capturedMail.expect(1);
        release.countDown();

        assertThat(reissue.get(30, TimeUnit.SECONDS).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokenRow(first).get("used_at")).isNotNull();
        assertThat(tokenRow(first).get("revoked_at")).isNull();              // 사용 기록은 바꾸지 않는다
        List<Map<String, Object>> rows = resetTokens(id);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).get("used_at")).isNull();
        assertThat(rows.get(1).get("revoked_at")).isNull();
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    // ------------------------------------------------------------------ X3 비밀번호 변경과 재설정

    @Test
    void aPasswordChangeThatCommitsFirstRevokesTheResetTokenSoTheInFlightResetIsInvalid() throws Exception {
        String jwt = signupAndLogin(EMAIL, OLD);                             // 로그인 1
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(userId(), raw);
        CountDownLatch inEncode = blockEncodeOf(NEW_RESET);

        CompletableFuture<Res> reset = CompletableFuture.supplyAsync(() -> confirm(raw, NEW_RESET));
        assertThat(inEncode.await(30, TimeUnit.SECONDS)).isTrue();
        Res change = putJson("/api/v1/me/password", json("currentPassword", OLD, "newPassword", NEW_CHANGE),
                "Authorization", bearer(jwt));
        assertThat(change.status()).isEqualTo(204);
        assertThat(tokenRow(tokenId).get("revoked_at")).isNotNull();
        release.countDown();

        assertInvalidToken(reset.get(30, TimeUnit.SECONDS));
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(BCRYPT.matches(NEW_CHANGE, passwordHash())).isTrue();     // 먼저 커밋한 쪽만 남는다
        assertThat(login(NEW_RESET).status()).isEqualTo(401);                // 로그인 2
        assertThat(login(NEW_CHANGE).status()).isEqualTo(200);               // 로그인 3
    }

    @Test
    void aResetThatCommitsFirstMakesAChangeThatAlreadyPassedBcryptConflictAndALaterChangeUnauthorized() throws Exception {
        String jwt = signupAndLogin(EMAIL, OLD);                             // 로그인 1
        String raw = CODEC.newRawToken();
        activeToken(userId(), raw);
        CountDownLatch changeInEncode = blockEncodeOf(NEW_CHANGE);           // 변경: 인증·현재 비밀번호 일치 뒤 새 해시 계산 중

        CompletableFuture<Res> change = CompletableFuture.supplyAsync(() -> putJson("/api/v1/me/password",
                json("currentPassword", OLD, "newPassword", NEW_CHANGE), "Authorization", bearer(jwt)));
        assertThat(changeInEncode.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(confirm(raw, NEW_RESET).status()).isEqualTo(204);
        release.countDown();

        Res conflicted = change.get(30, TimeUnit.SECONDS);
        assertThat(conflicted.status()).isEqualTo(409);
        assertThat(conflicted.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(BCRYPT.matches(NEW_RESET, passwordHash())).isTrue();

        reset(encoderSpy());
        Res later = putJson("/api/v1/me/password", json("currentPassword", NEW_RESET, "newPassword", NEW_CHANGE),
                "Authorization", bearer(jwt));
        assertThat(later.status()).isEqualTo(401);                           // 재설정 뒤 시작한 요청은 이전 JWT라 인증 실패
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(login(NEW_RESET).status()).isEqualTo(200);               // 로그인 2
    }

    // ------------------------------------------------------------------ 로그인·모든 기기 로그아웃·사용자 삭제

    @Test
    void aTokenFromALoginWhosePasswordCheckStartedBeforeTheResetIsRejected() throws Exception {
        signupAndLogin(EMAIL, OLD);                                          // 로그인 1
        String raw = CODEC.newRawToken();
        activeToken(userId(), raw);
        CountDownLatch insideBcrypt = new CountDownLatch(1);
        AtomicBoolean blockedOnce = new AtomicBoolean();
        doAnswer(inv -> {
            if (blockedOnce.compareAndSet(false, true)) {
                insideBcrypt.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return inv.callRealMethod();
        }).when(encoderSpy()).matches(eq(OLD), anyString());

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(() -> login(OLD));   // 로그인 2
        assertThat(insideBcrypt.await(30, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        assertThat(confirm(raw, NEW_RESET).status()).isEqualTo(204);
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(5);   // 로그인은 잠금을 잡지 않는다
        release.countDown();

        Res raced = racing.get(30, TimeUnit.SECONDS);
        assertThat(raced.status()).isEqualTo(200);
        String stale = raced.json().get("accessToken").asString();
        assertThat(verClaim(stale)).isZero();
        assertThat(get("/api/v1/me", "Authorization", bearer(stale)).status()).isEqualTo(401);
        reset(encoderSpy());
        Res fresh = login(NEW_RESET);                                        // 로그인 3
        assertThat(fresh.status()).isEqualTo(200);
        assertThat(verClaim(fresh.json().get("accessToken").asString())).isEqualTo(1L);
    }

    @Test
    void logoutAllAndResetBothSucceedAndBothIncrementsSurvive() {
        String jwt = signupAndLogin(EMAIL, OLD);
        String raw = CODEC.newRawToken();
        activeToken(userId(), raw);
        CyclicBarrier bothReady = new CyclicBarrier(2);
        doAnswer(inv -> {
            bothReady.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(anyString(), any());

        List<Res> results = concurrently(2, i -> i == 0
                ? confirm(raw, NEW_RESET)
                : postJson("/api/v1/me/logout-all", "", "Authorization", bearer(jwt)));

        assertThat(bothReady.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactly(204, 204);
        assertThat(tokenVersion()).isEqualTo(2L);
        assertThat(BCRYPT.matches(NEW_RESET, passwordHash())).isTrue();
    }

    @Test
    void aUserDeletedWhileTheConfirmIsHashingGetsInvalidToken() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = CODEC.newRawToken();
        activeToken(id, raw);
        CountDownLatch inEncode = blockEncodeOf(NEW_RESET);

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(() -> confirm(raw, NEW_RESET));
        assertThat(inEncode.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(jdbcTemplate.update("DELETE FROM users WHERE id = ?", id)).isEqualTo(1);   // 토큰은 CASCADE
        release.countDown();

        assertInvalidToken(racing.get(30, TimeUnit.SECONDS));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
        assertThat(capturedMail.sent()).isEmpty();
    }

    // ------------------------------------------------------------------ 원자성·롤백

    @Test
    void aUserUpdateFailureAfterConsumingRollsBackEverythingAndSendsNoMail() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(id, raw);
        Map<String, Object> before = userState();
        doThrow(new DataAccessResourceFailureException("x4 injected update failure"))
                .when(usersSpy()).resetPassword(anyLong(), anyString(), any());

        Res failed = confirm(raw, NEW_RESET);

        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(failed.body()).doesNotContain("x4 injected", "users", "Exception", raw);
        assertThat(tokenRow(tokenId).get("used_at")).isNull();               // 소비도 롤백
        assertThat(userState()).isEqualTo(before);                           // 해시·버전·인증 시각 그대로

        reset(usersSpy());
        capturedMail.expect(1);
        assertThat(confirm(raw, NEW_RESET).status()).isEqualTo(204);         // 같은 토큰을 다시 쓸 수 있다
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);                          // 실패한 요청의 메일은 없었다(작업자 FIFO)
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    @Test
    void aRevokeFailureRollsBackTheConsumeHashVersionAndEmailVerification() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(id, raw);
        Map<String, Object> before = userState();
        assertThat(before.get("email_verified_at")).isNull();
        doThrow(new DataAccessResourceFailureException("x4 injected revoke failure"))
                .when(tokensSpy()).revokeActive(anyLong(), eq(AccountTokenPurpose.PASSWORD_RESET), any());

        Res failed = confirm(raw, NEW_RESET);

        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(tokenRow(tokenId).get("used_at")).isNull();
        assertThat(userState()).isEqualTo(before);                           // email_verified_at·token_version 함께 롤백
        assertThat(capturedMail.sent()).isEmpty();

        reset(tokensSpy());
        capturedMail.expect(1);
        assertThat(confirm(raw, NEW_RESET).status()).isEqualTo(204);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        assertThat(userState().get("email_verified_at")).isNotNull();
    }

    @Test
    void aSuccessNoticeDeliveryFailureKeeps204AndTheCommittedReset() throws Exception {
        String jwt = signupAndLogin(EMAIL, OLD);
        String raw = CODEC.newRawToken();
        long tokenId = activeToken(userId(), raw);
        CountDownLatch attempted = new CountDownLatch(1);
        capturedMail.behavior(m -> {
            attempted.countDown();
            throw new IllegalStateException("x4 injected smtp failure");
        });

        Res res = confirm(raw, NEW_RESET);

        assertThat(res.status()).isEqualTo(204);
        assertThat(attempted.await(10, TimeUnit.SECONDS)).isTrue();          // 커밋 뒤 발송을 시도했고 실패했다
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(tokenVersion()).isEqualTo(1L);
        assertThat(tokenRow(tokenId).get("used_at")).isNotNull();
        assertThat(BCRYPT.matches(NEW_RESET, passwordHash())).isTrue();
        assertThat(get("/api/v1/me", "Authorization", bearer(jwt)).status()).isEqualTo(401);
    }
}
