package com.soloproject.backend.global.ratelimit;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 허용된 카운트 1회의 기록 (PX X2, SPEC §10.3 Q2). 실패 횟수 한도는 BCrypt 전에 이것을 예약하고, 성공·일치로 끝나면
 * {@link FixedWindowRateLimiter#release}로 <b>같은 창일 때만</b> 되돌린다. 한 예약은 한 번만 되돌릴 수 있다(중복 반환 방지).
 * 키 문자열(이메일·IP)은 {@link #toString()}에 나오지 않는다.
 */
public final class RateLimitReservation {

    private final RateLimitPolicy policy;
    /** 실제로 센 버킷의 키. 개별 키 또는 overflow면 null */
    private final String key;
    private final boolean overflow;
    private final long windowStart;
    private final AtomicBoolean released = new AtomicBoolean();

    RateLimitReservation(RateLimitPolicy policy, String key, boolean overflow, long windowStart) {
        this.policy = policy;
        this.key = key;
        this.overflow = overflow;
        this.windowStart = windowStart;
    }

    public RateLimitPolicy policy() {
        return policy;
    }

    /** 정책별 overflow 버킷(포화 중 새 키)으로 셌으면 true. 개별 키·엔드포인트 전체 버킷이면 false */
    public boolean overflow() {
        return overflow;
    }

    long windowStart() {
        return windowStart;
    }

    String key() {
        return key;
    }

    /** 처음 한 번만 true */
    boolean markReleased() {
        return released.compareAndSet(false, true);
    }

    @Override
    public String toString() {
        return "RateLimitReservation[policy=" + policy + ", overflow=" + overflow + ", windowStart=" + windowStart + "]";
    }
}
