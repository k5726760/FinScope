package com.soloproject.backend.global.ratelimit;

/**
 * 요청 제한 판정 결과 (PX X2).
 *
 * @param allowed           허용이면 true(카운트 1 증가됨)
 * @param retryAfterSeconds 거부일 때 {@code Retry-After}: 거부한 버킷의 창 끝까지 남은 초를 올림한 값, 최소 1. 허용이면 0
 * @param reservation       허용일 때 센 카운트의 예약(실패 횟수 한도의 되돌림용). 거부면 null
 */
public record RateLimitDecision(boolean allowed, long retryAfterSeconds, RateLimitReservation reservation) {

    static RateLimitDecision allow(RateLimitReservation reservation) {
        return new RateLimitDecision(true, 0, reservation);
    }

    static RateLimitDecision deny(long retryAfterSeconds) {
        return new RateLimitDecision(false, retryAfterSeconds, null);
    }
}
