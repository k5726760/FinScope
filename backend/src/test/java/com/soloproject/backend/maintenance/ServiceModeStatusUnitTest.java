package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/** Retry-After 계산 (SPEC §10.7): 미래면 남은 초 올림·최대 86,400, 없거나 지났으면 생략, UNKNOWN 30, OFF 없음 */
class ServiceModeStatusUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");

    private static ServiceModeStatus on(Instant end) {
        return new ServiceModeStatus(ServiceMode.ON, new ServiceModeRow(true, null, end, null, NOW, 1), NOW);
    }

    @Test
    void retryAfterForOn() {
        assertThat(on(NOW.plusSeconds(120)).retryAfterSeconds(NOW)).isEqualTo(120);
        assertThat(on(NOW.plusMillis(1)).retryAfterSeconds(NOW)).isEqualTo(1);              // 올림
        assertThat(on(NOW.plusSeconds(10).plusMillis(1)).retryAfterSeconds(NOW)).isEqualTo(11);
        assertThat(on(NOW.plusSeconds(86_400)).retryAfterSeconds(NOW)).isEqualTo(86_400);
        assertThat(on(NOW.plusSeconds(86_401)).retryAfterSeconds(NOW)).isEqualTo(86_400);    // 상한
        assertThat(on(NOW.plusSeconds(400 * 86_400L)).retryAfterSeconds(NOW)).isEqualTo(86_400);
        assertThat(on(NOW).retryAfterSeconds(NOW)).isNull();                                  // 지금 = 지남
        assertThat(on(NOW.minusSeconds(1)).retryAfterSeconds(NOW)).isNull();
        assertThat(on(null).retryAfterSeconds(NOW)).isNull();
    }

    @Test
    void retryAfterForUnknownAndOff() {
        assertThat(new ServiceModeStatus(ServiceMode.UNKNOWN, null, null).retryAfterSeconds(NOW)).isEqualTo(30);
        assertThat(new ServiceModeStatus(ServiceMode.OFF, new ServiceModeRow(false, null, null, null, NOW, 0), NOW).retryAfterSeconds(NOW))
                .isNull();
    }
}
