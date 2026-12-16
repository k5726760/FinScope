package com.soloproject.backend.maintenance;

import java.io.IOException;
import java.time.Clock;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 점검 차단 필터 (SPEC §10.7 접근표·§10.1 판정 순서, PX X9). SecurityConfig가 JWT 인증 필터 <b>뒤</b>, 인가 필터 <b>앞</b>에 둔다
 * (빈으로 등록하지 않는다: 서블릿 필터로 한 번 더 실행되지 않게).
 * <ul>
 *   <li>차단 대상은 두 가지뿐이다: 익명 허용 경로 중 회원가입({@code anonymousBlocked}), 그리고 인증된 요청의 {@code /api/v1/me/**} 중 점검 허용
 *       3개(PY Y1부터 이메일 인증 예외와 독립된 {@code SecurityConfig.MAINTENANCE_ALLOWED})를 뺀 경로({@code authenticatedBlocked}, 금융 API 17개·
 *       PY Y1 닉네임 수정과 앞으로 생길 /me 하위 업무 API 포함). 그 밖의 요청은 상태를 조회하지 않고 지나간다.</li>
 *   <li>판정 순서 401 → 503 → 403 → 404: 잘못된 JWT는 이 필터 전에 401이다. 토큰 없는 /me 요청은 판정하지 않고 넘겨 인가 단계가 401을 준다.
 *       인증된 요청만 여기서 503이고, 이메일 미인증(403)·역할(403)·소유권(404)은 그 뒤 단계다. 회원가입은 익명 허용이라 인가 단계의 익명 거부(401
 *       변환)를 거치지 않도록 여기서 직접 503을 쓴다.</li>
 *   <li>{@code ON}: 503 SERVICE_MAINTENANCE(종료 예정이 미래면 Retry-After). {@code UNKNOWN}: 503 SERVICE_STATUS_UNAVAILABLE, Retry-After 30.
 *       응답은 공통 오류 형식과 traceId다. 차단된 요청은 컨트롤러·서비스에 닿지 않으므로 업무 부수 효과가 없다.</li>
 * </ul>
 * 관리자 API·로그인·계정 복구·공개 조회는 차단 대상이 아니므로 점검 상태(조회 실패 포함)와 관계없이 기존 인증·권한 계약대로 동작한다.
 */
public final class MaintenanceGateFilter extends OncePerRequestFilter {

    private final RequestMatcher anonymousBlocked;
    private final RequestMatcher authenticatedBlocked;
    private final ServiceModeCache cache;
    private final JsonSecurityErrorHandler errors;
    private final Clock clock;

    public MaintenanceGateFilter(RequestMatcher anonymousBlocked, RequestMatcher authenticatedBlocked, ServiceModeCache cache,
                                 JsonSecurityErrorHandler errors, Clock clock) {
        this.anonymousBlocked = anonymousBlocked;
        this.authenticatedBlocked = authenticatedBlocked;
        this.cache = cache;
        this.errors = errors;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!blocked(request)) {
            chain.doFilter(request, response);
            return;
        }
        ServiceModeStatus status = cache.current();
        switch (status.mode()) {
            case OFF -> chain.doFilter(request, response);
            case ON -> errors.writeError(request, response, ErrorCode.SERVICE_MAINTENANCE, status.retryAfterSeconds(clock.instant()));
            case UNKNOWN -> errors.writeError(request, response, ErrorCode.SERVICE_STATUS_UNAVAILABLE,
                    ServiceModeStatus.UNKNOWN_RETRY_AFTER_SECONDS);
        }
    }

    private boolean blocked(HttpServletRequest request) {
        if (anonymousBlocked.matches(request)) {
            return true;
        }
        return authenticatedBlocked.matches(request) && authenticated();
    }

    private static boolean authenticated() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.isAuthenticated() && !(a instanceof AnonymousAuthenticationToken);
    }
}
