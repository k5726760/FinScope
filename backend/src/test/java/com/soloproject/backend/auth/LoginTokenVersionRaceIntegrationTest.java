package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PX X1, SPEC §10.1 로그인 경쟁 방지, AGENTS §9.5 로그인 경쟁): 지연 주입으로 로그인의 BCrypt 비교를 멈춘 사이에
 * 모든 기기 로그아웃이 token_version을 올리면, 로그인은 처음 SELECT에서 읽은 이전 버전으로 발급하므로 그 토큰은 401이다.
 * 로그인이 검증 뒤 버전을 다시 읽었다면 새 버전 토큰이 발급되어 이 테스트가 실패한다.
 * <p>
 * 지연은 테스트 전용 Mockito spy(PasswordEncoder)의 latch로만 건다(Thread.sleep에 기대지 않음, 운영 코드 변경 없음).
 * 로그인에는 트랜잭션이 없어 멈춘 동안 연결·잠금을 잡지 않으므로 logout-all이 기다리지 않고 끝난다.
 */
class LoginTokenVersionRaceIntegrationTest extends HttpApiTest {

    private static final String EMAIL = "race@example.com";
    private static final String PASSWORD = "Passw0rd!race";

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
        release.countDown();   // 실패해도 멈춘 요청 스레드를 남기지 않는다
        reset(spy());
    }

    private static long verClaim(String token) {
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        return JSON.readTree(payload).get("ver").asLong();
    }

    private long tokenVersion() {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE email = ?", Long.class, EMAIL);
    }

    @Test
    void tokenIssuedFromAPasswordCheckThatStartedBeforeLogoutAllIsRejected() throws Exception {
        String before = signupAndLogin(EMAIL, PASSWORD);
        CountDownLatch insideBcrypt = new CountDownLatch(1);
        doAnswer(inv -> {
            insideBcrypt.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(spy()).matches(eq(PASSWORD), anyString());

        CompletableFuture<Res> racing = CompletableFuture.supplyAsync(
                () -> postJson("/api/v1/auth/login", signupJson(EMAIL, PASSWORD)));
        assertThat(insideBcrypt.await(30, TimeUnit.SECONDS)).isTrue();   // SELECT(ver 0)를 마치고 BCrypt 비교 중

        long started = System.nanoTime();
        Res logout = postJson("/api/v1/me/logout-all", "", "Authorization", bearer(before));
        assertThat(logout.status()).isEqualTo(204);
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(5);   // 로그인이 잠금을 잡지 않음
        assertThat(tokenVersion()).isEqualTo(1L);

        release.countDown();
        Res login = racing.get(30, TimeUnit.SECONDS);
        assertThat(login.status()).isEqualTo(200);
        String stale = login.json().get("accessToken").asString();
        assertThat(verClaim(stale)).isZero();                            // 처음 읽은 버전으로 발급

        Res me = get("/api/v1/me", "Authorization", bearer(stale));
        assertThat(me.status()).isEqualTo(401);                          // 이전 버전 토큰은 살아남지 않는다
        assertThat(me.json().get("code").asString()).isEqualTo("UNAUTHORIZED");

        reset(spy());
        String fresh = postJson("/api/v1/auth/login", signupJson(EMAIL, PASSWORD)).json().get("accessToken").asString();
        assertThat(verClaim(fresh)).isEqualTo(1L);
        assertThat(get("/api/v1/me", "Authorization", bearer(fresh)).status()).isEqualTo(200);
    }

    @Test
    void wrongPasswordAndUnknownEmailStayIndistinguishableWithVersions() {
        signupAndLogin(EMAIL, PASSWORD);

        Res wrong = postJson("/api/v1/auth/login", signupJson(EMAIL, "Wrong-password-1"));
        Res unknown = postJson("/api/v1/auth/login", signupJson("nobody@example.com", PASSWORD));

        for (Res res : new Res[] {wrong, unknown}) {
            assertThat(res.status()).isEqualTo(401);
            assertThat(res.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        }
        assertThat(wrong.json().get("message")).isEqualTo(unknown.json().get("message"));
        assertThat(tokenVersion()).isZero();
    }
}
