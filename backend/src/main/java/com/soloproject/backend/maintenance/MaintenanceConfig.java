package com.soloproject.backend.maintenance;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.soloproject.backend.account.profile.image.ProfileImageOrphanCleaner;
import com.soloproject.backend.account.profile.image.ProfileImageProperties;
import com.soloproject.backend.importbatch.ImportFileCleaner;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;

/**
 * 유지보수 구성 (P5 5-8). 작업 빈은 항상 있지만(테스트가 직접 부른다) 자동 실행은 {@code app.maintenance.enabled=true}일 때만이다.
 * 전용 실행기는 스케줄러가 소유하며 앱 전체 Executor 빈으로 등록하지 않는다(기본 applicationTaskExecutor 구성을 바꾸지 않음).
 * <p>PY Y2 보완(2026-12-16 사용자 승인 A안): 프로필 사진 고아 파일 자동 정리는 유지보수 스위치와 전용 스위치
 * {@code app.profile-image.cleanup.enabled}(base·local·test 모두 false)가 <b>둘 다</b> true일 때만 연결된다. 유지보수만 켜면 기존 작업은
 * 그대로 돌고 사진 정리 일정은 아무것도 넣지 않는다(개발·MANUAL 자동 정리는 별도 승인, Y0 확정 정책). 이 스위치는 자동 고아 정리만
 * 제어하며, 사진 변경·삭제 뒤 이전 파일 삭제와 롤백 시 새 파일 삭제({@code ProfileImageService})는 바꾸지 않는다.
 */
@Configuration
@EnableConfigurationProperties(MaintenanceProperties.class)
public class MaintenanceConfig {

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "app.maintenance.enabled", havingValue = "true")
    public MaintenanceScheduler maintenanceScheduler(MaintenanceProperties props, DeadEventRecoverySweep sweep,
                                                     ForecastSafetyBatch safety, IdempotencyCleanupJob idempotency,
                                                     ImportFileCleaner uploads, OutboxRetentionJob published,
                                                     SnapshotRetentionJob snapshots, AccountTokenCleanupJob accountTokens,
                                                     ProfileImageOrphanCleaner profileImages,
                                                     ProfileImageProperties profileImageProperties,
                                                     @Value("${app.profile-image.cleanup.enabled:false}")
                                                     boolean profileImageCleanupEnabled) {
        return new MaintenanceScheduler(props, executor(props), sweep, safety, idempotency, uploads, published, snapshots,
                accountTokens, profileImageCleanupEnabled ? profileImages : null, profileImageProperties.cleanupMaxFiles());
    }

    /** 작업자 1, 대기 큐 queueCapacity(넘치면 거절 → 다음 일정). 종료 때 실행 중인 작업을 최대 30초 기다린다 */
    static ThreadPoolTaskExecutor executor(MaintenanceProperties props) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(props.queueCapacity());
        executor.setThreadNamePrefix("maintenance-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
