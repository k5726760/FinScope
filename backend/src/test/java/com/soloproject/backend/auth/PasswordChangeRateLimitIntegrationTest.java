package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

/**
 * PX X3 비밀번호 변경 요청 제한 연결 (SPEC §10.3: 전체 1분 60회, 현재 비밀번호 불일치 사용자 15분 5회). 시각은 창 시작에 맞춘
 * {@link MutableClock}이고, 테스트 사이 제한 상태는 기반 클래스가 비운다. 한 테스트 안의 한도는 실제 수치 그대로이며 요청마다 초기화하지 않는다.
 * <ul>
 *   <li>검사 순서: 인증(401이 먼저, 세지 않음) → 전체 한도(본문을 읽기 전, 형식 오류도 셈) → 형식 → 불일치 예약 → BCrypt</li>
 *   <li>불일치 5회 뒤 6번째는 맞는 비밀번호여도 429·{@code Retry-After}, 다른 사용자 키와 구분, 창이 지나면 다시 허용</li>
 *   <li>일치하면(같은 비밀번호 400 포함) 예약을 되돌린다</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
class PasswordChangeRateLimitIntegrationTest extends HttpApiTest {

    private static final Instant WINDOW = Instant.parse("2026-12-10T06:00:00Z");   // 1분·15분 창의 시작
    private static final String PATH = "/api/v1/me/password";
    private static final String OLD = "Passw0rd!old";
    private static final String NEW = "N3w-Passw0rd!";
    private static final String WRONG = "Wrong-pass-1";

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(WINDOW);
    }

    private long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long tokenVersion(String email) {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE email = ?", Long.class, email);
    }

    private int mismatchCount(String email) {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER,
                String.valueOf(userId(email)));
    }

    private int totalCount() {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.PASSWORD_CHANGE_TOTAL, null);
    }

    private Res change(String token, String current, String next) {
        return putJson(PATH, json("currentPassword", current, "newPassword", next), "Authorization", bearer(token));
    }

    private static void assertTooMany(Res res, String retryAfter) {
        assertThat(res.status()).isEqualTo(429);
        assertThat(res.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(res.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(res.json().has("errors")).isFalse();
    }

    @Test
    void afterFiveMismatchesTheSixthIs429EvenWithTheRightPasswordUntilTheWindowEnds() {
        String email = "limit@example.com";
        String token = signupAndLogin(email, OLD);
        for (int i = 1; i <= 5; i++) {
            Res r = change(token, WRONG, NEW);
            assertThat(r.status()).as("mismatch %d", i).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
            assertThat(mismatchCount(email)).isEqualTo(i);
        }

        assertTooMany(change(token, OLD, NEW), "900");                     // 15분 창 끝까지
        assertThat(mismatchCount(email)).isEqualTo(5);                     // 거부는 세지 않는다
        assertThat(tokenVersion(email)).isZero();

        clock.set(WINDOW.plus(Duration.ofMinutes(14)));
        assertTooMany(change(token, OLD, NEW), "60");                      // 같은 창: 남은 초 올림

        clock.set(WINDOW.plus(Duration.ofMinutes(15)));                    // 다음 창 (토큰 60분 유효)
        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);
        assertThat(tokenVersion(email)).isEqualTo(1L);
    }

    @Test
    void theMismatchLimitIsPerUser() {
        String a = "limit-a@example.com";
        String b = "limit-b@example.com";
        String tokenA = signupAndLogin(a, OLD);
        String tokenB = signupAndLogin(b, OLD);
        for (int i = 0; i < 5; i++) {
            assertThat(change(tokenA, WRONG, NEW).status()).isEqualTo(400);
        }

        assertTooMany(change(tokenA, OLD, NEW), "900");
        assertThat(change(tokenB, OLD, NEW).status()).isEqualTo(204);      // 다른 사용자 키는 영향 없음
        assertThat(mismatchCount(a)).isEqualTo(5);
        assertThat(mismatchCount(b)).isZero();
        assertThat(tokenVersion(a)).isZero();
        assertThat(tokenVersion(b)).isEqualTo(1L);
    }

    @Test
    void aMatchingCurrentPasswordReleasesTheReservationEvenWhenTheChangeFailsLater() {
        String email = "release@example.com";
        String token = signupAndLogin(email, OLD);
        for (int i = 0; i < 4; i++) {
            assertThat(change(token, WRONG, NEW).status()).isEqualTo(400);
        }
        assertThat(mismatchCount(email)).isEqualTo(4);

        Res same = change(token, OLD, OLD);                                // 일치 → 되돌림 → 같은 비밀번호 400
        assertThat(same.status()).isEqualTo(400);
        assertThat(same.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(mismatchCount(email)).isEqualTo(4);

        Res format = change(token, WRONG, "short");                        // 형식 오류는 예약까지 가지 않는다
        assertThat(format.status()).isEqualTo(400);
        assertThat(mismatchCount(email)).isEqualTo(4);

        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);       // 5번째 예약이 성공 후 되돌려짐
        assertThat(mismatchCount(email)).isEqualTo(4);
    }

    @Test
    void theEndpointTotalIsSixtyPerMinuteCountedBeforeTheBodyIsRead() {
        String email = "total@example.com";
        String token = signupAndLogin(email, OLD);
        String invalidBody = json("currentPassword", OLD, "newPassword", "x");   // 형식 오류(400)도 전체 한도에 센다
        for (int i = 1; i <= 60; i++) {
            Res r = putJson(PATH, invalidBody, "Authorization", bearer(token));
            assertThat(r.status()).as("request %d", i).isEqualTo(400);
        }
        assertThat(totalCount()).isEqualTo(60);
        assertThat(mismatchCount(email)).isZero();                          // 형식 오류는 불일치 예약 전

        clock.set(WINDOW.plusSeconds(30));
        assertTooMany(putJson(PATH, invalidBody, "Authorization", bearer(token)), "30");   // 형식보다 전체 한도가 먼저
        assertTooMany(change(token, OLD, NEW), "30");                       // 맞는 요청도 BCrypt·예약까지 가지 않는다
        assertThat(mismatchCount(email)).isZero();
        assertThat(tokenVersion(email)).isZero();

        clock.set(WINDOW.plusSeconds(60));                                  // 다음 1분 창
        assertThat(change(token, OLD, NEW).status()).isEqualTo(204);
    }

    @Test
    void unauthenticatedRequestsAre401FirstAndAreNotCountedByTheTotal() {
        String email = "auth-first@example.com";
        String token = signupAndLogin(email, OLD);
        for (int i = 0; i < 3; i++) {
            Res none = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW));
            Res forged = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW), "Authorization", bearer(token + "x"));
            assertThat(none.status()).isEqualTo(401);
            assertThat(forged.status()).isEqualTo(401);
        }
        assertThat(totalCount()).isZero();

        String invalidBody = json("currentPassword", OLD, "newPassword", "x");
        for (int i = 0; i < 60; i++) {
            assertThat(putJson(PATH, invalidBody, "Authorization", bearer(token)).status()).isEqualTo(400);
        }
        Res afterLimit = putJson(PATH, json("currentPassword", OLD, "newPassword", NEW));   // 한도가 차도 인증이 먼저
        assertThat(afterLimit.status()).isEqualTo(401);
        assertThat(afterLimit.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(totalCount()).isEqualTo(60);
    }
}
