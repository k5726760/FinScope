package com.soloproject.backend.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import com.soloproject.backend.global.config.TimeConfig;

/** 테스트에서 시각을 직접 움직이는 Clock (만료 경계 재현용). 운영 코드는 TimeConfig의 Clock을 그대로 쓴다. */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> now;
    private final ZoneId zone;

    public MutableClock(Instant start, ZoneId zone) {
        this.now = new AtomicReference<>(start);
        this.zone = zone;
    }

    public void set(Instant instant) {
        now.set(instant);
    }

    public void advance(Duration d) {
        now.updateAndGet(i -> i.plus(d));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId z) {
        return new MutableClockView(this, z);
    }

    @Override
    public Instant instant() {
        return now.get();
    }

    /** withZone 결과도 같은 시각 소스를 본다 */
    private static final class MutableClockView extends Clock {
        private final MutableClock source;
        private final ZoneId zone;

        MutableClockView(MutableClock source, ZoneId zone) {
            this.source = source;
            this.zone = zone;
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId z) { return new MutableClockView(source, z); }
        @Override public Instant instant() { return source.instant(); }
    }

    /** @Import(MutableClock.Config.class)로 기본 Clock 대신 쓴다 */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean
        @Primary
        public MutableClock mutableClock() {
            return new MutableClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                    TimeConfig.BUSINESS_ZONE);
        }
    }
}
