package com.soloproject.backend.analysis.forecast;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

/**
 * FORECAST 단일 요청 입력 한도 ({@code app.analysis.forecast.*}, P5 5-6 F11).
 * 예측은 기준 기간 전체를 모아 계산하므로 나눠 보내지 않는다(나누면 단일 요청과 같다고 보장할 수 없고, Java에서 다시 조합하면
 * 공식을 중복 구현한다). 그래서 한 요청이 read timeout(3초) 안에 끝나는 크기를 넘으면 잘라내지 않고 {@code INPUT_TOO_LARGE}로
 * 실패한다. 값은 실측으로 정했다: 기준 기간 입력 5만 건(설명 200자, 요청 24.6MB)까지 HTTP 최대 595ms(3회씩, 2026-11-27).
 * 측정하지 않은 더 큰 입력은 허용하지 않는다.
 *
 * @param maxTransactionsPerRequest 기준 기간 입력 거래 수 상한
 * @param maxRequestBytes           요청 JSON 크기 상한 (거래를 읽기 전에 SQL로 추정해 막고, 만든 뒤 실제 크기로 다시 확인)
 */
@Configuration
@EnableConfigurationProperties(ForecastConfig.Limits.class)
public class ForecastConfig {

    /** 기준 기간 개월 수 (SPEC §3.B 기본 3) */
    public static final int BASIS_MONTHS = 3;

    @ConfigurationProperties("app.analysis.forecast")
    public record Limits(@DefaultValue("50000") int maxTransactionsPerRequest,
                         @DefaultValue("25000000") long maxRequestBytes) {

        public Limits {
            if (maxTransactionsPerRequest < 1 || maxRequestBytes < 1) {
                throw new IllegalArgumentException("app.analysis.forecast: limits must be positive");
            }
        }
    }
}
