package com.soloproject.backend.maintenance;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 유지보수 작업 설정 ({@code app.maintenance.*}, P5 5-8 M13). {@code enabled}는 base·local·test 모두 false이고, 꺼져 있으면
 * 스케줄러·전용 실행기를 만들지 않는다. 기존 relay·CSV 워커의 활성화 값과는 별개다.
 *
 * @param maxRunDuration 작업 한 번의 시간 예산 (넘으면 남은 항목을 다음 실행으로)
 * @param queueCapacity  전용 실행기 대기 큐 (작업자 1)
 * @param accountTokens  계정 토큰 정리 (PX X2, 2026-12-10 추가)
 */
@ConfigurationProperties("app.maintenance")
public record MaintenanceProperties(@DefaultValue("false") boolean enabled,
                                    @DefaultValue("5m") Duration maxRunDuration,
                                    @DefaultValue("16") int queueCapacity,
                                    @DefaultValue Recovery recovery,
                                    @DefaultValue Safety safety,
                                    @DefaultValue Idempotency idempotency,
                                    @DefaultValue Uploads uploads,
                                    @DefaultValue Published published,
                                    @DefaultValue Snapshots snapshots,
                                    @DefaultValue AccountTokens accountTokens) {

    @ConstructorBinding
    public MaintenanceProperties {
        if (queueCapacity < 1 || maxRunDuration.isNegative() || maxRunDuration.isZero()) {
            throw new IllegalArgumentException("invalid app.maintenance settings");
        }
        // 안전 배치의 반복 방지 근거(최근 28일 SAFETY_BATCH)가 PUBLISHED 정리로 먼저 사라지지 않게 한다
        if (published.retention().compareTo(ForecastSafetyBatch.REPEAT_WINDOW) <= 0) {
            throw new IllegalArgumentException("app.maintenance.published.retention must exceed the 28-day repeat window");
        }
    }

    /** PX X2 이전 구성 요소만 받는 생성자(기존 호출 호환). 계정 토큰 정리는 기본값이다 */
    public MaintenanceProperties(boolean enabled, Duration maxRunDuration, int queueCapacity, Recovery recovery,
                                 Safety safety, Idempotency idempotency, Uploads uploads, Published published,
                                 Snapshots snapshots) {
        this(enabled, maxRunDuration, queueCapacity, recovery, safety, idempotency, uploads, published, snapshots,
                new AccountTokens(1000, 50));
    }

    /** DEAD 복구 스윕 (10분 fixedDelay: 이전 작업이 끝난 뒤가 아니라 제출 기준이며, 실행 중이면 건너뛴다) */
    public record Recovery(@DefaultValue("10m") Duration interval, @DefaultValue("500") int discover,
                           @DefaultValue("100") int start, @DefaultValue("500") int await) {
    }

    /** 04:00 KST 알림 보강 + 안전 배치 */
    public record Safety(@DefaultValue("2000") int inspect, @DefaultValue("500") int create,
                         @DefaultValue("200") int page, @DefaultValue("500") int backfillUsers) {
    }

    /** 매시 정각 멱등성 키 정리 */
    public record Idempotency(@DefaultValue("1000") int batchSize, @DefaultValue("100") int maxBatches) {
    }

    /** 03:30 KST 업로드 파일 정리 */
    public record Uploads(@DefaultValue("10000") int maxFiles) {
    }

    /** 04:45 KST PUBLISHED 정리 */
    public record Published(@DefaultValue("30d") Duration retention, @DefaultValue("1000") int batchSize,
                            @DefaultValue("50") int maxBatches) {
    }

    /** 04:30 KST 스냅샷 정리 */
    public record Snapshots(@DefaultValue("1000") int users) {
    }

    /** 매시 15분 KST 계정 토큰 정리 (PX X2, 사용·폐기·만료 후 7일 초과 행. 보존 기간은 고정값) */
    public record AccountTokens(@DefaultValue("1000") int batchSize, @DefaultValue("50") int maxBatches) {
    }
}
