package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

/** 단위 테스트: Spring 컨텍스트 없이 시간 정책을 확인한다 (AGENTS §1.1, §8). */
class TimeConfigTest {

    @Test
    void businessClockIsAsiaSeoul() {
        Clock clock = new TimeConfig().clock();
        assertThat(clock.getZone()).isEqualTo(ZoneId.of("Asia/Seoul"));
    }

    @Test
    void kstDateDiffersFromUtcDateAroundMidnight() {
        // UTC 2026-11-23 15:30 = KST 2026-11-24 00:30 → "오늘"은 KST 기준 11-24
        Clock fixed = Clock.fixed(Instant.parse("2026-11-23T15:30:00Z"), TimeConfig.BUSINESS_ZONE);
        assertThat(LocalDate.now(fixed)).isEqualTo(LocalDate.of(2026, 11, 24));
    }
}
