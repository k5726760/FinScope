package com.soloproject.backend.global.config;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * "오늘"은 항상 주입받은 {@link Clock}에서 얻는다 (AGENTS §1.1).
 * <ul>
 *   <li>{@code LocalDate.now()}, {@code Instant.now()}를 인자 없이 호출하지 않는다.</li>
 *   <li>업무 기준 시간대는 Asia/Seoul로 고정한다. DB의 TIMESTAMPTZ는 UTC로 저장한다 (SCHEMA §0).</li>
 *   <li>테스트는 {@code Clock.fixed(...)}로 날짜를 고정한다 (AGENTS §8).</li>
 * </ul>
 */
@Configuration
public class TimeConfig {

    /** 업무 기준 시간대 */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    @Bean
    public Clock clock() {
        return Clock.system(BUSINESS_ZONE);
    }
}
