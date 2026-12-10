package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.user.UserRepository;

/**
 * PX X2 로그인 요청 제한 연결 (SPEC §10.3: 전체 120/1분, IP 10/1분, 이메일 실패 5/15분). 시각은 창 시작에 맞춘 {@link MutableClock}이다.
 * 테스트 사이 제한 상태는 기반 클래스가 비우고, 한 테스트 안의 한도는 실제 수치 그대로다. 실제 HTTP 요청은 모두 같은 루프백 IP
 * ({@link #LOOPBACK_KEY})에서 온다.
 * <p>
 * 2026-12-10 X2 보완(사용자 승인): 실제 HTTP 서버는 접속 주소(remoteAddr)를 바꿀 수 없으므로, 여러 IP에서 오는 전체 한도 시나리오는 같은
 * 컨텍스트의 MockMvc(Security 필터·인터셉터·예외 처리 포함, 요청마다 테스트용 사설 주소 지정)로 확인한다. 운영 IP 식별 정책
 * ({@code getRemoteAddr()}만 사용, {@code X-Forwarded-For} 미신뢰)과 한도 수치는 그대로다. 사용자 조회 DB 오류는 {@link UserRepository}
 * 스파이로 특정 이메일 조회에만 예외를 넣는다(실제 PostgreSQL 중단·설정 변경 없음).
 */
@Import(MutableClock.Config.class)
@AutoConfigureMockMvc
class LoginRateLimitIntegrationTest extends HttpApiTest {

    private static final Instant WINDOW = Instant.parse("2026-12-10T04:00:00Z");   // 1분·15분 창의 시작
    private static final String EMAIL = "limit@example.com";
    private static final String PASSWORD = "Passw0rd!limit";
    /** 테스트 HTTP 클라이언트({@code localhost}, IPv4 우선)의 요청이 {@code ClientIpResolver}로 정규화된 IP 키 */
    private static final String LOOPBACK_KEY = "127.0.0.1";
    /** 형식 오류(400) 본문: 전체·IP 한도는 세지만 이메일 실패 예약·사용자 조회·BCrypt까지 가지 않는다 */
    private static final String INVALID_BODY = "{\"email\":\"\",\"password\":\"x\"}";
    private static final String DB_ERROR_EMAIL = "db-error@example.com";

    @Autowired private MutableClock clock;
    @Autowired private MockMvc mockMvc;
    @MockitoSpyBean private UserRepository users;

    @BeforeEach
    void setUp() {
        clock.set(WINDOW);
        assertThat(postJson("/api/v1/auth/signup", signupJson(EMAIL, PASSWORD)).status()).isEqualTo(201);
    }

    private Res login(String email, String password) {
        return postJson("/api/v1/auth/login", signupJson(email, password));
    }

    private int failureCount(String key) {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_FAILURE_EMAIL, key);
    }

    private int ipCount(String key) {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_IP, key);
    }

    private int totalCount() {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_TOTAL, null);
    }

    /** 같은 컨텍스트의 MockMvc로 지정한 접속 주소에서 로그인 요청을 보낸다(헤더로 주소를 바꾸지 않는다) */
    private MockHttpServletResponse loginFrom(String remoteAddr, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .with(request -> {
                            request.setRemoteAddr(remoteAddr);
                            return request;
                        }))
                .andReturn().getResponse();
    }

    private static void assertMockTooMany(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)).get("code").asString())
                .isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.getHeader("Retry-After")).isEqualTo("60");
    }

    private static void assertTooMany(Res r, String retryAfter) {
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(r.header("Retry-After")).isEqualTo(retryAfter);
        assertThat(r.body()).doesNotContain(PASSWORD);
    }

    @Test
    void sixthFailureForOneEmailIsRefusedEvenWithTheRightPasswordUntilTheWindowEnds() {
        for (int i = 0; i < 5; i++) {
            assertThat(login(EMAIL, "wrong-password").status()).isEqualTo(401);
        }
        assertThat(failureCount(EMAIL)).isEqualTo(5);
        clock.set(WINDOW.plusSeconds(61));   // IP 1분 창은 넘기고 이메일 15분 창 안
        assertTooMany(login(EMAIL, PASSWORD), String.valueOf(15 * 60 - 61));

        clock.set(WINDOW.plus(Duration.ofMinutes(15)));
        assertThat(login(EMAIL, PASSWORD).status()).isEqualTo(200);
        assertThat(failureCount(EMAIL)).as("성공하면 같은 창의 예약을 되돌린다").isZero();
    }

    @Test
    void emailKeyIsTrimmedAndCaseInsensitiveWithoutChangingTheLookup() {
        login(EMAIL, "wrong-password");
        login("  LIMIT@Example.com ", "wrong-password");
        login("Limit@example.COM", "wrong-password");
        assertThat(failureCount(EMAIL)).isEqualTo(3);
    }

    @Test
    void successReleasesOnlyItsOwnReservationAndFailuresKeepTheirs() {
        for (int i = 0; i < 4; i++) {
            login(EMAIL, "wrong-password");
        }
        assertThat(login(EMAIL, PASSWORD).status()).isEqualTo(200);
        assertThat(failureCount(EMAIL)).isEqualTo(4);
        assertThat(login(EMAIL, "wrong-password").status()).isEqualTo(401);
        clock.set(WINDOW.plusSeconds(60));
        assertTooMany(login(EMAIL, PASSWORD), String.valueOf(15 * 60 - 60));
    }

    @Test
    void unknownEmailsAreCountedTheSameWay() {
        for (int i = 0; i < 5; i++) {
            assertThat(login("nobody@example.com", "wrong-password").status()).isEqualTo(401);
        }
        clock.set(WINDOW.plusSeconds(60));
        assertTooMany(login("nobody@example.com", "wrong-password"), String.valueOf(15 * 60 - 60));
    }

    @Test
    void eleventhLoginFromOneIpInAMinuteIsRefusedBeforeTheBodyIsRead() {
        for (int i = 0; i < 10; i++) {
            assertThat(login("user" + i + "@example.com", "wrong-password").status()).isEqualTo(401);
        }
        Res refused = postJson("/api/v1/auth/login", "{broken json");
        assertTooMany(refused, "60");
        clock.set(WINDOW.plusSeconds(60));
        assertThat(login(EMAIL, PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void invalidBodiesCountTowardsTheIpLimitButDoNotReserveTheEmail() {
        for (int i = 0; i < 3; i++) {
            assertThat(postJson("/api/v1/auth/login", json("email", "", "password", "x")).status()).isEqualTo(400);
        }
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).as("IP 키 하나뿐, 이메일 키 없음").isEqualTo(1);
        assertThat(RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_TOTAL, null)).isEqualTo(3);
    }

    @Test
    void endpointTotalOf120AppliesAcrossKeys() {
        // 2026-12-10 보완: 실제 HTTP 요청 하나로 루프백 IP 키가 정확히 LOOPBACK_KEY인지 먼저 확인한다(이전에는 "127.0.0.1" 키를 가정만 했다)
        assertThat(postJson("/api/v1/auth/login", INVALID_BODY).status()).isEqualTo(400);
        assertThat(ipCount(LOOPBACK_KEY)).isEqualTo(1);
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).isEqualTo(1);
        // 이전 버킷 상태를 직접 채워 루프백 하나로도 전체 한도를 확인한다
        for (int i = 0; i < 120; i++) {
            rateLimiter.tryAcquire(RateLimitPolicy.LOGIN_TOTAL, null);
        }
        assertTooMany(login(EMAIL, PASSWORD), "60");
        assertThat(ipCount(LOOPBACK_KEY)).as("전체 한도에서 거부되면 IP 카운트를 세지 않는다").isEqualTo(1);
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).as("이메일 키도 만들지 않는다").isEqualTo(1);
    }

    @Test
    void totalOf120IsReachedFromManyIpsWithoutAnyIpReachingItsOwnLimit() throws Exception {
        // 12개 IP × 10회 = 120회, 어느 IP도 11번째 요청을 보내지 않는다
        for (int ip = 1; ip <= 12; ip++) {
            for (int i = 0; i < 10; i++) {
                assertThat(loginFrom("10.0.0." + ip, INVALID_BODY).getStatus()).isEqualTo(400);
            }
        }
        assertThat(totalCount()).isEqualTo(120);
        for (int ip = 1; ip <= 12; ip++) {
            assertThat(ipCount("10.0.0." + ip)).isEqualTo(10);
        }
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).isEqualTo(12);

        // 새 IP의 첫 요청이 전체 한도로 429. 전체 한도에서 멈추므로 새 IP 키를 만들지도 세지도 않는다
        assertMockTooMany(loginFrom("10.0.1.1", INVALID_BODY));
        assertThat(ipCount("10.0.1.1")).isZero();
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).isEqualTo(12);
        assertThat(totalCount()).as("거부된 요청은 전체 카운트를 넘기지 않는다").isEqualTo(120);

        // 다음 1분 창에는 같은 새 IP가 다시 통과한다(형식 오류 400까지 간다)
        clock.set(WINDOW.plusSeconds(60));
        assertThat(loginFrom("10.0.1.1", INVALID_BODY).getStatus()).isEqualTo(400);
        assertThat(ipCount("10.0.1.1")).isEqualTo(1);
    }

    @Test
    void ipLimitRefusalIsDistinguishedFromTheTotalLimit() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(loginFrom("10.0.2.1", INVALID_BODY).getStatus()).isEqualTo(400);
        }
        // 11번째: 전체 한도(120)는 남았고 IP 한도(10)를 넘어 429. 전체는 먼저 세므로 11, IP는 10에서 멈춘다
        assertMockTooMany(loginFrom("10.0.2.1", INVALID_BODY));
        assertThat(totalCount()).isEqualTo(11);
        assertThat(ipCount("10.0.2.1")).isEqualTo(10);
        // 같은 창에서 다른 IP는 거부되지 않는다(전체 한도가 원인이 아님)
        assertThat(loginFrom("10.0.2.2", INVALID_BODY).getStatus()).isEqualTo(400);
        assertThat(ipCount("10.0.2.2")).isEqualTo(1);
        assertThat(totalCount()).isEqualTo(12);
    }

    @Test
    void userLookupDatabaseErrorIs500AndKeepsTheFailureReservation() {
        doThrow(new DataAccessResourceFailureException("simulated user lookup failure"))
                .when(users).findByEmailIgnoringCase(DB_ERROR_EMAIL);
        for (int i = 1; i <= 5; i++) {
            Res r = login(DB_ERROR_EMAIL, PASSWORD);
            assertThat(r.status()).isEqualTo(500);
            assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(r.json().has("accessToken")).isFalse();
            assertThat(r.body()).doesNotContain("simulated", "SELECT", "select", "users", "Exception", PASSWORD,
                    TEST_JWT_SECRET);
            assertThat(failureCount(DB_ERROR_EMAIL)).as("DB 오류는 실패 예약을 되돌리지 않는다").isEqualTo(i);
        }
        // 6번째는 실패 한도로 사용자 조회 전에 거부된다
        clock.set(WINDOW.plusSeconds(60));
        assertTooMany(login(DB_ERROR_EMAIL, PASSWORD), String.valueOf(15 * 60 - 60));
        verify(users, times(5)).findByEmailIgnoringCase(DB_ERROR_EMAIL);

        // 다른 이메일의 성공은 기존대로 자기 예약만 되돌린다
        assertThat(login(EMAIL, PASSWORD).status()).isEqualTo(200);
        assertThat(failureCount(EMAIL)).isZero();
        assertThat(failureCount(DB_ERROR_EMAIL)).isEqualTo(5);
    }

    @Test
    void otherEndpointsAreNotLimitedInX2() {
        String token = login(EMAIL, PASSWORD).json().get("accessToken").asString();
        for (int i = 0; i < 30; i++) {
            assertThat(get("/api/v1/me", "Authorization", bearer(token)).status()).isEqualTo(200);
        }
    }
}
