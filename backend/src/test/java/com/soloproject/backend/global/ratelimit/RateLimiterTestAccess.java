package com.soloproject.backend.global.ratelimit;

/**
 * 테스트 소스 전용: 요청 제한기의 패키지 내부 기능을 다른 패키지의 테스트가 쓰게 한다 (PX X2). 운영 코드에는 상태를 외부에서 초기화하는
 * 공개 API가 없다. 통합 테스트 기반은 테스트마다 {@link #reset}만 부르고(한 테스트 안의 제한은 실제 값 그대로), 요청마다 초기화하지 않는다.
 */
public final class RateLimiterTestAccess {

    private RateLimiterTestAccess() {
    }

    /** 개별 키 맵·키 수·전체 버킷 6개·overflow 버킷(PY Y2부터 6개)을 모두 초기 상태로 */
    public static void reset(FixedWindowRateLimiter limiter) {
        limiter.clear();
    }

    /** 현재 창 기준 카운트. key가 null이면 전체·overflow 버킷 */
    public static int currentCount(FixedWindowRateLimiter limiter, RateLimitPolicy policy, String key) {
        return limiter.currentCount(policy, key);
    }

    public static int trackedKeyCount(FixedWindowRateLimiter limiter) {
        return limiter.trackedKeyCount();
    }
}
