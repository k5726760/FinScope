package com.soloproject.backend.global.ratelimit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 요청 제한기의 주기 정리 (PX X2, SPEC §10.3 "조회 때와 주기 정리 때 같은 방식"). 창이 끝난 개별 키만 지운다.
 * 메모리만 다루고 DB에 접근하지 않으므로 DB 유지보수 스위치({@code app.maintenance.enabled})와 별개로 항상 실행된다.
 * 기존 스케줄러 풀(크기 4)에서 짧게 끝난다.
 */
@Component
public class RateLimitSweeper {

    private final FixedWindowRateLimiter limiter;

    public RateLimitSweeper(FixedWindowRateLimiter limiter) {
        this.limiter = limiter;
    }

    @Scheduled(initialDelayString = "${app.rate-limit.sweep-interval:60s}",
            fixedDelayString = "${app.rate-limit.sweep-interval:60s}")
    public void sweep() {
        limiter.purgeExpired();
    }
}
