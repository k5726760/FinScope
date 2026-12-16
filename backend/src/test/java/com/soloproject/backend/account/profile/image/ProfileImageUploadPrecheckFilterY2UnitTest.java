package com.soloproject.backend.account.profile.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;
import com.soloproject.backend.support.MutableClock;

import jakarta.servlet.http.HttpServletRequestWrapper;

/**
 * 단위 테스트 (PY Y2, 설계 §5.6): 사진 업로드 사전 검사 필터. 요청 제한(사용자 1시간 10회, 결과와 무관한 시도 수) → {@code Content-Length} 사전 거부
 * 순서, 본문·파라미터를 읽지 않음, {@code PUT /api/v1/me/profile-image}만 대상, 조회·삭제는 세지 않음.
 */
class ProfileImageUploadPrecheckFilterY2UnitTest {

    private static final Instant WINDOW = Instant.parse("2026-12-16T03:00:00Z");
    private static final String PATH = "/api/v1/me/profile-image";

    private final MutableClock clock = new MutableClock(WINDOW, ZoneOffset.UTC);
    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(clock);
    private final JsonSecurityErrorHandler errors = mock(JsonSecurityErrorHandler.class);
    private final ProfileImageUploadPrecheckFilter filter = new ProfileImageUploadPrecheckFilter(limiter, errors);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(long userId) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject(Long.toString(userId)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    /** 본문·파라미터를 읽으면 실패하는 요청 */
    private static final class NoBodyRequest extends HttpServletRequestWrapper {
        final AtomicInteger reads = new AtomicInteger();
        private final long contentLength;

        NoBodyRequest(MockHttpServletRequest r, long contentLength) {
            super(r);
            this.contentLength = contentLength;
        }

        @Override public long getContentLengthLong() { return contentLength; }
        @Override public int getContentLength() { return contentLength > Integer.MAX_VALUE ? -1 : (int) contentLength; }

        @Override public jakarta.servlet.ServletInputStream getInputStream() { reads.incrementAndGet(); throw new AssertionError("body read"); }
        @Override public java.io.BufferedReader getReader() { reads.incrementAndGet(); throw new AssertionError("body read"); }
        @Override public String getParameter(String n) { reads.incrementAndGet(); throw new AssertionError("parameter read"); }
        @Override public java.util.Map<String, String[]> getParameterMap() { reads.incrementAndGet(); throw new AssertionError("parameter read"); }
        @Override public java.util.Collection<jakarta.servlet.http.Part> getParts() { reads.incrementAndGet(); throw new AssertionError("parts read"); }
    }

    private record Req(String method, String path, long contentLength) {
    }

    /** {@code contentLength}가 음수면 Content-Length 없음(청크 전송) */
    private static Req request(String method, String path, long contentLength) {
        return new Req(method, path, contentLength);
    }

    private boolean passes(Req r) throws Exception {
        MockHttpServletRequest raw = new MockHttpServletRequest(r.method(), r.path());
        raw.setContentType("multipart/form-data; boundary=x");
        NoBodyRequest req = new NoBodyRequest(raw, r.contentLength());
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, new MockHttpServletResponse(), chain);
        assertThat(req.reads).hasValue(0);
        return chain.getRequest() != null;
    }

    private int count(long userId) {
        return RateLimiterTestAccess.currentCount(limiter, RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER, Long.toString(userId));
    }

    @Test
    void tenAttemptsPerUserPerHourThen429WithRetryAfterAndTheBodyIsNeverRead() throws Exception {
        authenticate(7);
        for (int i = 1; i <= 10; i++) {
            assertThat(passes(request("PUT", PATH, 1000))).isTrue();
            assertThat(count(7)).isEqualTo(i);
        }
        clock.advance(Duration.ofMinutes(59).plusSeconds(59));
        assertThat(passes(request("PUT", PATH, 1000))).isFalse();
        verify(errors).writeError(any(), any(), eq(ErrorCode.TOO_MANY_REQUESTS), eq(1L));
        clock.advance(Duration.ofSeconds(1));   // 다음 창
        assertThat(passes(request("PUT", PATH, 1000))).isTrue();
        assertThat(count(7)).isEqualTo(1);
    }

    @Test
    void usersAreCountedSeparately() throws Exception {
        authenticate(1);
        for (int i = 0; i < 10; i++) {
            passes(request("PUT", PATH, 10));
        }
        assertThat(passes(request("PUT", PATH, 10))).isFalse();
        authenticate(2);
        assertThat(passes(request("PUT", PATH, 10))).isTrue();
    }

    @Test
    void anOversizedContentLengthIs413AfterCountingAndWithoutReadingTheBody() throws Exception {
        authenticate(3);
        long limit = ProfileImageProcessor.MAX_BYTES + 64 * 1024;
        assertThat(ProfileImageUploadPrecheckFilter.MAX_CONTENT_LENGTH).isEqualTo(2_162_688L);
        assertThat(passes(request("PUT", PATH, limit))).isTrue();   // 정확히 상한은 통과
        assertThat(passes(request("PUT", PATH, limit + 1))).isFalse();
        verify(errors).writeError(any(), any(), eq(ErrorCode.FILE_TOO_LARGE), eq(ProfileImageErrors.TOO_LARGE_MESSAGE), isNull());
        assertThat(count(3)).isEqualTo(2);   // 413도 시도로 센다
        assertThat(passes(request("PUT", PATH, -1))).isTrue();   // Content-Length 없음(청크): 여기서는 거부하지 않는다
    }

    @Test
    void whenTheLimitIsReachedTheOversizedRequestIs429First() throws Exception {
        authenticate(4);
        for (int i = 0; i < 10; i++) {
            passes(request("PUT", PATH, 10));
        }
        assertThat(passes(request("PUT", PATH, 50_000_000))).isFalse();
        verify(errors).writeError(any(), any(), eq(ErrorCode.TOO_MANY_REQUESTS), anyLong());
        verify(errors, never()).writeError(any(), any(), eq(ErrorCode.FILE_TOO_LARGE), any(), any());
    }

    @Test
    void onlyPutOnTheExactPathIsCheckedAndGetDeleteAreNotCounted() throws Exception {
        authenticate(5);
        for (String[] c : new String[][] {{"GET", PATH}, {"DELETE", PATH}, {"POST", PATH}, {"PUT", PATH + "/x"}, {"PUT", "/api/v1/me"},
                {"PUT", "/api/v1/me/profile-images"}}) {
            for (int i = 0; i < 12; i++) {
                assertThat(passes(request(c[0], c[1], 50_000_000))).as(c[0] + " " + c[1]).isTrue();
            }
        }
        assertThat(count(5)).isZero();
    }

    @Test
    void withoutAnAuthenticatedJwtTheFilterDoesNothing() throws Exception {
        assertThat(passes(request("PUT", PATH, 50_000_000))).isTrue();
        verify(errors, never()).writeError(any(), any(), any(), any());
    }
}
