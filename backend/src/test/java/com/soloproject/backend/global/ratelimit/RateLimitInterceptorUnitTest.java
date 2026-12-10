package com.soloproject.backend.global.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import com.soloproject.backend.auth.AuthController;
import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.support.MutableClock;

/**
 * PX X2 요청 제한 인터셉터와 IP 키 (SPEC §10.3 검사 순서 2·3·키 정규화). 요청 본문은 읽지 않는다. DB·서버 없음.
 */
class RateLimitInterceptorUnitTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"), ZoneOffset.UTC);
    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor(limiter);

    static class Handlers {
        @RateLimited(total = RateLimitPolicy.LOGIN_TOTAL, ip = RateLimitPolicy.LOGIN_IP)
        public void login() {
        }

        @RateLimited(total = RateLimitPolicy.PASSWORD_CHANGE_TOTAL)
        public void totalOnly() {
        }

        @RateLimited(total = RateLimitPolicy.LOGIN_IP)
        public void misconfigured() {
        }

        public void unlimited() {
        }
    }

    private static HandlerMethod handler(String name) throws NoSuchMethodException {
        return new HandlerMethod(new Handlers(), Handlers.class.getMethod(name));
    }

    private static MockHttpServletRequest request(String remoteAddr) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        r.setRemoteAddr(remoteAddr);
        r.setContent("{not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));   // 본문은 보지 않는다
        return r;
    }

    private boolean pass(String name, MockHttpServletRequest req) throws Exception {
        return interceptor.preHandle(req, new MockHttpServletResponse(), handler(name));
    }

    @Test
    void loginEndpointIsLimitedPerIpAndTheRefusalCarriesRetryAfter() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(pass("login", request("203.0.113.7"))).isTrue();
        }
        assertThatThrownBy(() -> pass("login", request("203.0.113.7")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
                    assertThat(e.errorCode().status().value()).isEqualTo(429);
                    assertThat(e.retryAfterSeconds()).isEqualTo(60L);
                });
        // 다른 IP는 영향 없음
        assertThat(pass("login", request("203.0.113.8"))).isTrue();
    }

    @Test
    void forwardedHeadersAreIgnored() throws Exception {
        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest r = request("198.51.100.1");
            r.addHeader("X-Forwarded-For", "10.9.9." + i);   // 바꿔 보내도
            r.addHeader("Forwarded", "for=10.8.8." + i);
            r.addHeader("X-Real-IP", "10.7.7." + i);
            assertThat(pass("login", r)).isTrue();
        }
        MockHttpServletRequest spoofed = request("198.51.100.1");
        spoofed.addHeader("X-Forwarded-For", "192.0.2.200");
        assertThatThrownBy(() -> pass("login", spoofed)).isInstanceOf(ApiException.class);
    }

    @Test
    void totalIsCountedFirstAndKeepsCountingEvenWhenTheIpLimitRefuses() throws Exception {
        for (int i = 0; i < 11; i++) {
            try {
                pass("login", request("203.0.113.7"));
            } catch (ApiException expected) {
                // 11번째는 IP 한도에서 거부
            }
        }
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_TOTAL, null)).isEqualTo(11);
        // 전체 120을 채우면 새 IP도 전체 한도로 거부
        for (int i = 11; i < 120; i++) {
            pass("login", request("10.1." + (i / 200) + "." + (i % 200)));
        }
        assertThatThrownBy(() -> pass("login", request("10.2.0.1")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.retryAfterSeconds()).isEqualTo(60L));
        assertThat(limiter.currentCount(RateLimitPolicy.LOGIN_IP, "10.2.0.1")).as("전체에서 거부되면 IP는 세지 않는다")
                .isZero();
    }

    @Test
    void handlersWithoutTheAnnotationAndNonMethodHandlersPassUntouched() throws Exception {
        for (int i = 0; i < 200; i++) {
            assertThat(pass("unlimited", request("203.0.113.7"))).isTrue();
        }
        assertThat(interceptor.preHandle(request("203.0.113.7"), new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(limiter.trackedKeyCount()).isZero();
        for (int i = 0; i < 60; i++) {
            assertThat(pass("totalOnly", request("203.0.113.7"))).isTrue();
        }
        assertThatThrownBy(() -> pass("totalOnly", request("203.0.113.9"))).isInstanceOf(ApiException.class);
        assertThat(limiter.trackedKeyCount()).as("IP 한도 없는 엔드포인트는 IP 키를 만들지 않는다").isZero();
    }

    @Test
    void misconfiguredAnnotationFailsLoudly() {
        assertThatThrownBy(() -> pass("misconfigured", request("203.0.113.7"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void loginControllerMethodCarriesTheConfirmedLimits() throws Exception {
        Method login = AuthController.class.getMethod("login", LoginRequest.class);
        RateLimited limits = login.getAnnotation(RateLimited.class);
        assertThat(limits.total()).isEqualTo(RateLimitPolicy.LOGIN_TOTAL);
        assertThat(limits.ip()).containsExactly(RateLimitPolicy.LOGIN_IP);
    }

    @Test
    void ipKeysAreNormalizedWithoutNameLookups() {
        assertThat(ClientIpResolver.normalize("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(ClientIpResolver.normalize("010.000.000.001")).isEqualTo("10.0.0.1");
        assertThat(ClientIpResolver.normalize("0:0:0:0:0:0:0:1")).isEqualTo(ClientIpResolver.normalize("::1"));
        assertThat(ClientIpResolver.normalize("[::1]")).isEqualTo(ClientIpResolver.normalize("::1"));
        assertThat(ClientIpResolver.normalize("2001:DB8::1")).isEqualTo(ClientIpResolver.normalize("2001:db8:0:0:0:0:0:1"));
        assertThat(ClientIpResolver.normalize("::ffff:192.0.2.1")).isEqualTo("192.0.2.1");
        // 리터럴이 아니거나 범위를 벗어나면 이름 조회 없이 원래 값 그대로 키로 쓴다
        assertThat(ClientIpResolver.normalize("999.1.1.1")).isEqualTo("raw:999.1.1.1");
        assertThat(ClientIpResolver.normalize("example.invalid")).isEqualTo("raw:example.invalid");
        assertThat(ClientIpResolver.normalize("zz::1")).isEqualTo("raw:zz::1");
        assertThat(ClientIpResolver.normalize(null)).isEqualTo("unknown");
        assertThat(ClientIpResolver.normalize(" ")).isEqualTo("unknown");
    }
}
