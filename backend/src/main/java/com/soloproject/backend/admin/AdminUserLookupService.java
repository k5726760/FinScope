package com.soloproject.backend.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.soloproject.backend.admin.dto.AdminUserView;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;

/**
 * 권한 부여 전 대상 회원 확인 (SPEC §10.5, API §9.3, 2026-12-26 사용자 승인). 읽기만 하며 DB·감사 기록을 바꾸지 않는다.
 * <p>
 * 순서: 관리자별 한도({@link RateLimitPolicy#ADMIN_USER_LOOKUP_USER}, 없는 회원을 포함한 모든 시도를 세고 되돌리지 않음) → 로그 → 조회 1회.
 * 한도를 넘으면 조회하지 않는다. 로그에는 관리자 번호와 대상 번호만 남긴다(이메일·응답 내용 금지).
 * <p>
 * 한계: 한도는 서버 메모리에 있어 재시작하면 초기화되고, 번호를 차례로 넣는 조회를 늦출 뿐 완전히 막지는 못한다.
 */
@Service
public class AdminUserLookupService {

    /** 없는 회원과 탈퇴한 회원을 구분하지 않는다(탈퇴는 행 삭제라 구분할 수도 없다) */
    static final String USER_NOT_FOUND_MESSAGE = "회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.";

    private static final Logger log = LoggerFactory.getLogger(AdminUserLookupService.class);

    private final AdminQueryService queries;
    private final FixedWindowRateLimiter rateLimiter;

    public AdminUserLookupService(AdminQueryService queries, FixedWindowRateLimiter rateLimiter) {
        this.queries = queries;
        this.rateLimiter = rateLimiter;
    }

    public AdminUserView lookup(long actorUserId, long targetUserId) {
        RateLimitDecision decision = rateLimiter.tryAcquire(RateLimitPolicy.ADMIN_USER_LOOKUP_USER, String.valueOf(actorUserId));
        if (!decision.allowed()) {
            log.warn("admin user lookup limited actorUserId={} targetUserId={}", actorUserId, targetUserId);
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, decision.retryAfterSeconds());
        }
        log.info("admin user lookup actorUserId={} targetUserId={}", actorUserId, targetUserId);
        return queries.user(targetUserId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, USER_NOT_FOUND_MESSAGE));
    }
}
