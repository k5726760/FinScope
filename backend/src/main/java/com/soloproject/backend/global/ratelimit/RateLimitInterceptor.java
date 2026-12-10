package com.soloproject.backend.global.ratelimit;

import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * {@link RateLimited} 엔드포인트의 전체 한도 → IP 한도 (PX X2, SPEC §10.3 검사 순서 2·3).
 * <ul>
 *   <li>Spring Security 필터(인증) 뒤, 핸들러 인자(요청 본문·{@code @Valid}) 처리 전에 실행된다. 그래서 형식 오류(400)보다 먼저 429가 나고
 *       BCrypt·사용자 조회까지 가지 않는다. 점검 판정(X9)은 Security 체인 안에 들어가므로 이 순서(인증 → 점검 → 요청 제한)를 지킨다.</li>
 *   <li>하나라도 초과하면 {@code 429 TOO_MANY_REQUESTS} + {@code Retry-After}이고 뒤 단계로 가지 않는다. 앞에서 센 카운트는 되돌리지 않는다.</li>
 *   <li>계정 존재와 무관하게 같은 키로 센다(요청 본문을 보지 않는다).</li>
 * </ul>
 * 예외는 DispatcherServlet의 예외 처리로 기존 {@code GlobalExceptionHandler} 공통 형식이 된다.
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final FixedWindowRateLimiter limiter;

    public RateLimitInterceptor(FixedWindowRateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RateLimited limits = method.getMethodAnnotation(RateLimited.class);
        if (limits == null) {
            return true;
        }
        if (limits.total().kind() != RateLimitPolicy.Kind.ENDPOINT_TOTAL || limits.ip().length > 1) {
            throw new IllegalStateException("invalid @RateLimited configuration");
        }
        enforce(limiter.tryAcquire(limits.total(), null));
        for (RateLimitPolicy ip : limits.ip()) {
            if (ip.kind() != RateLimitPolicy.Kind.KEYED) {
                throw new IllegalStateException("invalid @RateLimited ip policy");
            }
            enforce(limiter.tryAcquire(ip, ClientIpResolver.resolve(request)));
        }
        return true;
    }

    /** 거부면 429 + Retry-After (창 끝까지 남은 초 올림, 최소 1) */
    static void enforce(RateLimitDecision decision) {
        if (!decision.allowed()) {
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, decision.retryAfterSeconds());
        }
    }
}
