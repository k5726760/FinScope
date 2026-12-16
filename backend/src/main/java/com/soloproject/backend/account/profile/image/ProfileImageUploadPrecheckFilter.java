package com.soloproject.backend.account.profile.image;

import java.io.IOException;

import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;

import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 프로필 사진 업로드 사전 검사 (PY Y2, SPEC §11.3·§10.3, 설계 §5.5·§5.6). {@code PUT /api/v1/me/profile-image}에만 적용한다.
 * <ul>
 *   <li>위치: Spring Security 필터 체인(인증 401 → 점검 503 → 이메일 인증 403) <b>뒤</b>, {@code DispatcherServlet}(멀티파트 본문 해석) <b>앞</b>.
 *       기존 {@code RateLimitInterceptor}는 멀티파트 해석 뒤에 실행되므로 이 정책에 쓰지 않는다.</li>
 *   <li>① 요청 제한: 사용자 id 키 {@link RateLimitPolicy#PROFILE_IMAGE_UPLOAD_USER}(1시간 10회)를 결과와 관계없이 1 센다(예약·되돌림 없음).
 *       초과면 본문을 읽지 않고 {@code 429 TOO_MANY_REQUESTS} + {@code Retry-After}.</li>
 *   <li>② {@code Content-Length}가 사진 최대 크기 + 멀티파트 여유(2MB + 64KiB)보다 크면 본문을 읽지 않고 {@code 413 FILE_TOO_LARGE}(사진 문구).
 *       {@code Content-Length}가 없으면(청크 전송) 여기서는 거부하지 않고, 전역 멀티파트 상한(파일 10MB·요청 11MB)과 컨트롤러의 파일 크기 검사
 *       (2MB 초과 413)가 막는다.</li>
 * </ul>
 * 이 필터는 본문·파라미터를 읽지 않는다({@code getParameter}·{@code getParts} 호출 없음). 빈으로 직접 등록하지 않고
 * {@link ProfileImageConfig}가 이 경로에만 등록한다.
 */
public final class ProfileImageUploadPrecheckFilter extends OncePerRequestFilter {

    /** 사전 검사 상한: 사진 2MB + 멀티파트 경계·헤더 여유 64KiB */
    public static final long MAX_CONTENT_LENGTH = ProfileImageProcessor.MAX_BYTES + 64L * 1024;

    private final FixedWindowRateLimiter limiter;
    private final JsonSecurityErrorHandler errors;

    public ProfileImageUploadPrecheckFilter(FixedWindowRateLimiter limiter, JsonSecurityErrorHandler errors) {
        this.limiter = limiter;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !HttpMethod.PUT.matches(request.getMethod()) || !SecurityConfig.PROFILE_IMAGE_PATH.equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Long userId = authenticatedUserId();
        if (userId == null) {
            chain.doFilter(request, response);   // 인증 없는 요청은 Security가 이미 401로 끝낸다(방어적 통과)
            return;
        }
        RateLimitDecision decision = limiter.tryAcquire(RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER, Long.toString(userId));
        if (!decision.allowed()) {
            errors.writeError(request, response, ErrorCode.TOO_MANY_REQUESTS, decision.retryAfterSeconds());
            return;
        }
        if (request.getContentLengthLong() > MAX_CONTENT_LENGTH) {
            errors.writeError(request, response, ErrorCode.FILE_TOO_LARGE, ProfileImageErrors.TOO_LARGE_MESSAGE, null);
            return;
        }
        chain.doFilter(request, response);
    }

    private static Long authenticatedUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        try {
            return CurrentUser.id(jwt);
        } catch (ApiException e) {
            return null;
        }
    }
}
