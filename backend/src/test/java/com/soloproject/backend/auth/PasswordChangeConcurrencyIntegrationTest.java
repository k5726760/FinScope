package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 동시성 통합 테스트 (PX X3, SPEC §10.4 R10·§10.1, AGENTS §9.5 로그인 경쟁): 각 요청은 실제 별도 트랜잭션이고(@Transactional 롤백 방식 아님),
 * 경쟁 시점은 테스트 전용 Mockito spy의 latch·barrier로만 맞춘다(Thread.sleep에 기대지 않음, 운영 코드에 제어 수단 없음).
 * <ul>
 *   <li>두 변경이 모두 같은 이전 해시로 BCrypt를 통과한 뒤 진행 → 204 1건·409 1건, token_version +1, 진 쪽이 이긴 쪽을 덮어쓰지 않음</li>
 *   <li>모든 기기 로그아웃과 경쟁(둘 다 인증 통과 뒤) → users 잠금으로 직렬화, 둘 다 204, token_version +2(증가 유실 없음)</li>
 *   <li>변경 전에 BCrypt 검증을 시작한 로그인이 발급한 토큰은 이전 버전이라 401, 새 비밀번호 로그인은 200</li>
 * </ul>
 * 한 테스트의 실제 로그인 요청은 10회 이하다.
 */
class PasswordChangeConcurrencyIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/password";
    private static final String EMAIL = "x3-race@example.com";
    private static final String OLD = "Passw0rd!old";
    private static final String NEW_A = "N3w-Passw0rd!A";
    private static final String NEW_B = "N3w-Passw0rd!B";
    private static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(SecurityConfig.BCRYPT_STRENGTH);

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private AccountLockTimeout lockTimeout;

    private final CountDownLatch release = new CountDownLatch(1);

    private PasswordEncoder encoderSpy() {
        return AopTestUtils.getUltimateTargetObject(passwordEncoder);
    }

    private AccountLockTimeout lockSpy() {
        return AopTestUtils.getUltimateTargetObject(lockTimeout);
    }

    @BeforeEach
    void resetSpies() {
        reset(encoderSpy(), lockSpy());
    }

    @AfterEach
    void releaseBlocked() {
        release.countDown();   // 실패해도 멈춘 요청 스레드를 남기지 않는다
        reset(encoderSpy(), lockSpy());
    }

    private long tokenVersion() {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE email = ?", Long.class, EMAIL);
    }

    private String passwordHash() {
        return jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class, EMAIL);
    }

    private int mismatchCount() {
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, String.valueOf(id));
    }

    private Res change(String token, String current, String next) {
        return putJson(PATH, json("currentPassword", current, "newPassword", next), "Authorization", bearer(token));
    }

    private Res login(String password) {
        return postJson("/api/v1/auth/login", signupJson(EMAIL, password));
    }

    private static long verClaim(String token) {
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        return JSON.readTree(payload).get("ver").asLong();
    }

    @Test
    void twoChangesThatBothPassedBcryptYieldOne204AndOne409AndOneIncrement() {
        String token = signupAndLogin(EMAIL, OLD);                          // 로그인 1
        String hashBefore = passwordHash();
        CyclicBarrier bothMatched = new CyclicBarrier(2);
        // encode는 현재 비밀번호 일치(트랜잭션 밖 해시 조회·BCrypt 비교) 뒤에 불린다. 두 요청이 모두 여기 올 때까지 쓰기를 막는다
        doAnswer(inv -> {
            bothMatched.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(encoderSpy()).encode(any());

        List<Res> results = concurrently(2, i -> change(token, OLD, i == 0 ? NEW_A : NEW_B));

        assertThat(bothMatched.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(204, 409);
        Res conflict = results.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
        assertThat(conflict.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        assertThat(conflict.body()).doesNotContain(NEW_A, NEW_B, OLD, "$2");
        assertThat(tokenVersion()).isEqualTo(1L);                           // 정확히 +1
        String hashAfter = passwordHash();
        assertThat(hashAfter).isNotEqualTo(hashBefore);
        boolean aWon = BCRYPT.matches(NEW_A, hashAfter);
        boolean bWon = BCRYPT.matches(NEW_B, hashAfter);
        assertThat(aWon ^ bWon).as("exactly one new password is stored").isTrue();
        assertThat(mismatchCount()).isZero();                               // 두 요청 모두 일치 → 예약 되돌림

        reset(encoderSpy());
        String winner = aWon ? NEW_A : NEW_B;
        String loser = aWon ? NEW_B : NEW_A;
        assertThat(login(loser).status()).isEqualTo(401);                   // 로그인 2: 진 쪽은 반영되지 않음
        Res fresh = login(winner);                                          // 로그인 3
        assertThat(fresh.status()).isEqualTo(200);
        String freshToken = fresh.json().get("accessToken").asString();

        // 첫 변경 커밋 뒤 이전 비밀번호로 새로 시도하면 현재 비밀번호 불일치(400)이고 실패 예약이 남는다
        Res stale = change(freshToken, OLD, "An0ther-Passw0rd");
        assertThat(stale.status()).isEqualTo(400);
        assertThat(stale.json().get("code").asString()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
        assertThat(mismatchCount()).isEqualTo(1);
        assertThat(tokenVersion()).isEqualTo(1L);
    }

    @Test
    void changeAndLogoutAllAuthenticatedBeforeEitherWriteBothSucceedAndBothIncrementsSurvive() {
        String token = signupAndLogin(EMAIL, OLD);                          // 로그인 1
        CyclicBarrier bothAuthenticated = new CyclicBarrier(2);
        // runVoid는 두 요청 모두 인증을 통과한 뒤(비밀번호 변경은 BCrypt·새 해시 계산 뒤) 컨트롤러·서비스에서 불린다
        doAnswer(inv -> {
            bothAuthenticated.await(20, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(lockSpy()).runVoid(anyString(), any());

        List<Res> results = concurrently(2, i -> i == 0
                ? change(token, OLD, NEW_A)
                : postJson("/api/v1/me/logout-all", "", "Authorization", bearer(token)));

        assertThat(bothAuthenticated.isBroken()).isFalse();
        assertThat(results).extracting(Res::status).containsExactly(204, 204);
        assertThat(tokenVersion()).isEqualTo(2L);                           // 로그아웃의 증가를 덮어쓰지 않음
        assertThat(BCRYPT.matches(NEW_A, passwordHash())).isTrue();         // 해시 조건은 로그아웃의 영향을 받지 않음

        reset(lockSpy());
        assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(401);
        Res fresh = login(NEW_A);                                           // 로그인 2
        assertThat(fresh.status()).isEqualTo(200);
        assertThat(verClaim(fresh.json().get("accessToken").asString())).isEqualTo(2L);
    }

    @Test
    void aTokenFromALoginWhosePasswordCheckStartedBeforeTheChangeIsRejected() throws Exception {
        String token = signupAndLogin(EMAIL, OLD);                          // 로그인 1
        CountDownLatch insideBcrypt = new CountDownLatch(1);
        AtomicBoolean blockedOnce = new AtomicBoolean();
        // 첫 번째 matches(OLD) 호출(= 경쟁 로그인)만 멈춘다. 비밀번호 변경의 matches는 그대로 통과한다
        doAnswer(inv -> {
            if (blockedOnce.compareAndSet(false, true)) {
                insideBcrypt.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return inv.callRealMethod();
        }).when(encoderSpy()).matches(eq(OLD), anyString());

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(() -> login(OLD));   // 로그인 2
        assertThat(insideBcrypt.await(30, TimeUnit.SECONDS)).isTrue();     // SELECT(해시·ver 0)를 마치고 BCrypt 비교 중

        long started = System.nanoTime();
        assertThat(change(token, OLD, NEW_A).status()).isEqualTo(204);
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(5);   // 로그인은 잠금을 잡지 않는다
        assertThat(tokenVersion()).isEqualTo(1L);

        release.countDown();
        Res raced = racing.get(30, TimeUnit.SECONDS);
        assertThat(raced.status()).isEqualTo(200);                          // 이전 해시로 검증을 통과했으므로 발급은 된다
        String stale = raced.json().get("accessToken").asString();
        assertThat(verClaim(stale)).isZero();                               // 처음 읽은 버전으로 발급
        Res me = get("/api/v1/me", "Authorization", bearer(stale));
        assertThat(me.status()).isEqualTo(401);                             // 이후 인증에서 무효
        assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");

        reset(encoderSpy());
        assertThat(login(OLD).status()).isEqualTo(401);                     // 로그인 3
        Res fresh = login(NEW_A);                                           // 로그인 4
        assertThat(fresh.status()).isEqualTo(200);
        assertThat(verClaim(fresh.json().get("accessToken").asString())).isEqualTo(1L);
        assertThat(get("/api/v1/me", "Authorization", bearer(fresh.json().get("accessToken").asString())).status())
                .isEqualTo(200);
    }
}
