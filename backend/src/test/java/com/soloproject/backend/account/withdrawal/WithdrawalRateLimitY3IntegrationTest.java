package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (PY Y3, SPEC §11.6, 설계 §5.6·§10.3): 회원 탈퇴의 현재 비밀번호 불일치는 비밀번호 변경과 <b>같은 키</b>
 * ({@link RateLimitPolicy#CURRENT_PASSWORD_MISMATCH_USER}, 15분 5회)를 쓴다. 두 기능을 번갈아 호출해도 합계 5회를 넘지 못하고(두 순서),
 * 초과 뒤에는 맞는 비밀번호도 두 기능 모두 429·{@code Retry-After}이며 탈퇴하지 않는다. 일치하면 같은 창일 때 되돌리고, 창이 지나면 다시
 * 허용되며, 다른 사용자 키와 구분된다. 동시 요청도 한도를 넘지 못한다. 로그인 실패 한도와 비밀번호 재설정은 영향이 없다.
 * 시각은 창 시작에 맞춘 {@link MutableClock}이다.
 */
@Import(MutableClock.Config.class)
class WithdrawalRateLimitY3IntegrationTest extends WithdrawalTestSupport {

    private static final Instant WINDOW = Instant.parse("2026-12-16T06:00:00Z");
    private static final String NEW = "N3w-Passw0rd!y3";

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(WINDOW);
    }

    private int mismatchCount(Account a) {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, String.valueOf(a.id()));
    }

    private Res change(Account a, String current) {
        return putJson("/api/v1/me/password", json("currentPassword", current, "newPassword", NEW), auth(a));
    }

    private static void assertTooMany(Res res, String retryAfter) {
        assertThat(res.status()).as(res.body()).isEqualTo(429);
        assertThat(res.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(res.header("Retry-After")).isEqualTo(retryAfter);
    }

    private static void assertMismatch(Res res) {
        assertThat(res.status()).as(res.body()).isEqualTo(400);
        assertThat(res.json().get("code").asString()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
    }

    @Test
    void threeWithdrawalFailuresThenTwoPasswordChangeFailuresLimitBoth() {
        Account a = verified("y3-rl-a@example.com");
        for (int i = 1; i <= 3; i++) {
            assertMismatch(withdraw(a, WRONG));
            assertThat(mismatchCount(a)).isEqualTo(i);
        }
        for (int i = 4; i <= 5; i++) {
            assertMismatch(change(a, WRONG));
            assertThat(mismatchCount(a)).isEqualTo(i);
        }
        assertTooMany(withdraw(a, PASSWORD), "900");                               // 맞는 비밀번호도 거부, 탈퇴하지 않음
        assertTooMany(change(a, PASSWORD), "900");
        assertThat(mismatchCount(a)).isEqualTo(5);
        assertThat(userExists(a.id())).isTrue();
        assertThat(allWithdrawalAudits()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, a.id())).isZero();
    }

    @Test
    void threePasswordChangeFailuresThenTwoWithdrawalFailuresLimitBoth() {
        Account a = verified("y3-rl-b@example.com");
        for (int i = 0; i < 3; i++) {
            assertMismatch(change(a, WRONG));
        }
        for (int i = 0; i < 2; i++) {
            assertMismatch(withdraw(a, WRONG));
        }
        assertThat(mismatchCount(a)).isEqualTo(5);
        assertTooMany(withdraw(a, PASSWORD), "900");
        assertTooMany(change(a, PASSWORD), "900");
        assertThat(userExists(a.id())).isTrue();

        clock.set(WINDOW.plus(Duration.ofMinutes(14)));
        assertTooMany(withdraw(a, PASSWORD), "60");                                 // 같은 창: 남은 초 올림
        clock.set(WINDOW.plus(Duration.ofMinutes(15)));                             // 다음 창(토큰 60분 유효)
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);
        assertThat(userExists(a.id())).isFalse();
    }

    @Test
    void aMatchingPasswordReleasesTheSharedReservationEvenWhenTheWithdrawalFailsLater() {
        Account only = admin("y3-rl-admin@example.com");
        for (int i = 0; i < 4; i++) {
            assertMismatch(withdraw(only, WRONG));
        }
        Res lastAdmin = withdraw(only, PASSWORD);                                   // 일치 → 되돌림 → 트랜잭션에서 409
        assertThat(lastAdmin.status()).isEqualTo(409);
        assertThat(mismatchCount(only)).isEqualTo(4);
        Res format = postJson(PATH, "{}", auth(only));                              // 형식 오류는 예약까지 가지 않는다
        assertThat(format.status()).isEqualTo(400);
        assertThat(mismatchCount(only)).isEqualTo(4);
        assertMismatch(withdraw(only, WRONG));                                      // 5번째
        assertTooMany(withdraw(only, PASSWORD), "900");
    }

    @Test
    void theCounterIsPerUserAndLoginAndResetLimitsAreUntouched() {
        Account a = verified("y3-rl-c@example.com");
        Account b = verified("y3-rl-d@example.com");
        for (int i = 0; i < 5; i++) {
            assertMismatch(withdraw(a, WRONG));
        }
        assertTooMany(withdraw(a, PASSWORD), "900");
        assertThat(mismatchCount(b)).isZero();
        int loginFailuresBefore = RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_FAILURE_EMAIL, a.email());
        assertThat(loginFailuresBefore).isZero();                                   // 탈퇴 불일치는 로그인 실패 한도에 세지 않는다
        Res login = postJson("/api/v1/auth/login", signupJson(a.email(), PASSWORD));
        assertThat(login.status()).isEqualTo(200);                                  // 로그인은 그대로 가능
        assertThat(postJson("/api/v1/auth/password-reset/request", json("email", a.email())).status()).isEqualTo(202);
        assertThat(withdraw(b, PASSWORD).status()).isEqualTo(204);                  // 다른 사용자는 영향 없음
    }

    @Test
    void concurrentWrongWithdrawalsAndChangesCannotExceedFiveInTotal() {
        Account a = verified("y3-rl-e@example.com");
        List<Res> results = concurrently(12, i -> i % 2 == 0 ? withdraw(a, WRONG) : change(a, WRONG));

        long mismatches = results.stream().filter(r -> r.status() == 400).count();
        long limited = results.stream().filter(r -> r.status() == 429).count();
        assertThat(mismatches).isEqualTo(5);
        assertThat(limited).isEqualTo(7);
        assertThat(mismatchCount(a)).isEqualTo(5);
        assertTooMany(withdraw(a, PASSWORD), "900");
        assertThat(userExists(a.id())).isTrue();
    }
}
