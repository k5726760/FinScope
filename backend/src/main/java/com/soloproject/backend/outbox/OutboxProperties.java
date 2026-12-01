package com.soloproject.backend.outbox;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Outbox relay 설정 ({@code app.outbox.relay.*}, SPEC §3.C, SCHEMA §7, P5 K1·K3·K6·Q4·Q5).
 *
 * @param enabled           자동 실행 여부. base·local·test 모두 false (승인 없이 개발 DB 이벤트를 소비하지 않음)
 * @param pollInterval      polling 간격 (5초)
 * @param maxPerTick        polling 한 번에 처리하는 최대 이벤트 수 (10). 한꺼번에 선점하지 않고 처리 직전에 1건씩 선점한다
 * @param lease             선점 유효 시간 (120초). {@code locked_until > now}이면 유효, {@code <= now}이면 만료
 * @param leaseCap          한 선점(claim_token)의 최대 수명 (15분, 잠정값). 연장해도 최초 선점 시각 + 이 값을 넘지 않는다
 * @param workers           relay 작업자 수 (1)
 * @param maxFailures       실제 실패 횟수 한도 (5번째 실패에서 DEAD)
 * @param maxReschedules    버전 불일치 재예약 한도 (5)
 * @param backoffBase       첫 실패 후 대기 (10초). n번째 실패 후 대기 = min(base × 2^(n−1), backoffMax)
 * @param backoffMax        최대 대기 (600초)
 * @param circuitOpenDelay  서킷 차단으로 반납할 때 대기 (30초, OPEN 유지 시간과 같게)
 * @param circuitOpenJitter 서킷 차단 대기에 더하는 최대 지터 (5초)
 * @param shutdownTimeout   종료 시 작업자 대기 시간
 */
@ConfigurationProperties("app.outbox.relay")
public record OutboxProperties(@DefaultValue("false") boolean enabled,
                               @DefaultValue("5s") Duration pollInterval,
                               @DefaultValue("10") int maxPerTick,
                               @DefaultValue("120s") Duration lease,
                               @DefaultValue("15m") Duration leaseCap,
                               @DefaultValue("1") int workers,
                               @DefaultValue("5") int maxFailures,
                               @DefaultValue("5") int maxReschedules,
                               @DefaultValue("10s") Duration backoffBase,
                               @DefaultValue("600s") Duration backoffMax,
                               @DefaultValue("30s") Duration circuitOpenDelay,
                               @DefaultValue("5s") Duration circuitOpenJitter,
                               @DefaultValue("30s") Duration shutdownTimeout) {

    public OutboxProperties {
        if (maxPerTick < 1 || workers < 1 || maxFailures < 1 || maxReschedules < 0) {
            throw new IllegalArgumentException("invalid app.outbox.relay settings");
        }
        if (lease.isNegative() || lease.isZero() || leaseCap.compareTo(lease) < 0) {
            throw new IllegalArgumentException("app.outbox.relay.lease-cap must be >= lease > 0");
        }
    }

    /** 운영 기본값 (테스트에서 일부만 바꿀 때 쓴다) */
    public static OutboxProperties defaults() {
        return new OutboxProperties(false, Duration.ofSeconds(5), 10, Duration.ofSeconds(120), Duration.ofMinutes(15),
                1, 5, 5, Duration.ofSeconds(10), Duration.ofSeconds(600), Duration.ofSeconds(30),
                Duration.ofSeconds(5), Duration.ofSeconds(30));
    }
}
