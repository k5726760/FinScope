package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

/**
 * 통합 테스트 (PY Y3, 설계 §7.2 #1): 로그인이 해시·{@code token_version}을 읽고 BCrypt 비교하는 동안 탈퇴가 커밋되면, 그 로그인이 발급한
 * 토큰은 다음 요청에서 401이고(사용자 행 없음) 다시 로그인하면 {@code INVALID_CREDENTIALS}다. BCrypt 지연은 테스트 전용 spy로 첫 비교만
 * 세운다(탈퇴 요청의 비교는 그대로 진행). 실제 PostgreSQL·실제 HTTP 요청이다.
 */
class WithdrawalLoginRaceY3IntegrationTest extends WithdrawalTestSupport {

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    private final CountDownLatch release = new CountDownLatch(1);

    private PasswordEncoder spy() {
        return AopTestUtils.getUltimateTargetObject(passwordEncoder);
    }

    @BeforeEach
    void resetSpy() {
        reset(spy());
    }

    @AfterEach
    void releaseBlockedLogin() {
        release.countDown();
        reset(spy());
    }

    @Test
    void scenario1ATokenIssuedByALoginThatOverlappedTheWithdrawalIsRejected() throws Exception {
        Account a = verified("y3-login-race@example.com");
        AtomicBoolean first = new AtomicBoolean(true);
        CountDownLatch insideBcrypt = new CountDownLatch(1);
        doAnswer(inv -> {
            if (first.getAndSet(false)) {                                              // 경쟁하는 로그인의 비교만 세운다
                insideBcrypt.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return inv.callRealMethod();
        }).when(spy()).matches(eq(PASSWORD), anyString());

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(
                () -> postJson("/api/v1/auth/login", signupJson(a.email(), PASSWORD)));
        assertThat(insideBcrypt.await(30, TimeUnit.SECONDS)).isTrue();                // 로그인 SELECT 완료, BCrypt 중

        Res w = withdraw(a, PASSWORD);
        assertThat(w.status()).as(w.body()).isEqualTo(204);
        release.countDown();

        Res login = racing.get(30, TimeUnit.SECONDS);
        if (login.status() == 200) {                                                 // 발급됐다면 다음 요청에서 거부
            String token = login.json().get("accessToken").asString();
            Res me = get("/api/v1/me", "Authorization", bearer(token));
            assertThat(me.status()).isEqualTo(401);
            assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        } else {
            assertThat(login.status()).as(login.body()).isEqualTo(401);
        }
        Res again = postJson("/api/v1/auth/login", signupJson(a.email(), PASSWORD));
        assertThat(again.status()).isEqualTo(401);
        assertThat(again.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(userExists(a.id())).isFalse();
    }
}
