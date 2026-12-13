package com.soloproject.backend.maintenance;

import java.time.Duration;
import java.time.Instant;

/**
 * 한 시점의 점검 판정 (SPEC §10.7). {@code row}는 판정에 쓴 정상 조회값이고 {@code UNKNOWN}이면 null이다. {@code checkedAt}은 마지막 정상 조회 시각
 * (조회 시작 시각 또는 같은 인스턴스의 커밋 직후 시각)이며 정상 조회값이 한 번도 없으면 null이다.
 */
public record ServiceModeStatus(ServiceMode mode, ServiceModeRow row, Instant checkedAt) {

    /** {@code Retry-After} 상한 (SPEC §10.7): 86,400초 */
    public static final long MAX_RETRY_AFTER_SECONDS = 86_400;
    /** {@code UNKNOWN} 응답의 {@code Retry-After} (SPEC §10.7 Q4) */
    public static final long UNKNOWN_RETRY_AFTER_SECONDS = 30;

    /**
     * 차단 응답의 {@code Retry-After}(초). {@code ON}: 종료 예정이 미래이면 남은 초를 올림(최대 86,400), 없거나 이미 지났으면 null(헤더 생략).
     * {@code UNKNOWN}: 30. {@code OFF}: null(차단하지 않음).
     */
    public Long retryAfterSeconds(Instant now) {
        return switch (mode) {
            case UNKNOWN -> UNKNOWN_RETRY_AFTER_SECONDS;
            case OFF -> null;
            case ON -> {
                Instant end = row.expectedEndAt();
                if (end == null || !end.isAfter(now)) {
                    yield null;
                }
                Duration left = Duration.between(now, end);
                long seconds = left.getSeconds() + (left.getNano() > 0 ? 1 : 0);
                yield Math.min(seconds, MAX_RETRY_AFTER_SECONDS);
            }
        };
    }
}
