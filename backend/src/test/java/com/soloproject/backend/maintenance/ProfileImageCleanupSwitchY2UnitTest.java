package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

import com.soloproject.backend.account.profile.image.ProfileImageOrphanCleaner;
import com.soloproject.backend.account.profile.image.ProfileImageProperties;
import com.soloproject.backend.importbatch.ImportFileCleaner;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;

/**
 * PY Y2 보완 A안(2026-12-16 사용자 승인): 프로필 사진 고아 파일 자동 정리 전용 스위치 {@code app.profile-image.cleanup.enabled}.
 * 사진 고아 정리는 유지보수 스위치와 전용 스위치가 <b>둘 다</b> true일 때만 자동 실행된다. DB·스케줄 시각 없이 실제
 * {@link MaintenanceConfig} 빈 조건으로 네 조합을 확인한다(작업 빈은 가짜, 일정 진입 메서드를 직접 부른다). 실제 Spring 컨텍스트의
 * 네 조합은 {@code RecoveryWiringConfigTest}(둘 다 OFF)·
 * {@code ProfileImageCleanupMaintenanceOffY2IntegrationTest}·{@code ProfileImageCleanupMaintenanceOnY2IntegrationTest}·
 * {@code MaintenanceSchedulerWiringIntegrationTest}(둘 다 ON)가 확인한다.
 */
class ProfileImageCleanupSwitchY2UnitTest {

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    /** 실제 application*.yml로 값만 확인한다(DB 접속 없음, OS 환경 변수 무시) */
    private static Environment resolve(String profile) {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return new HashMap<>();
            }
        };
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class).web(WebApplicationType.NONE)
                .environment(env).logStartupInfo(false).run("--spring.profiles.active=" + profile);
        try {
            return ctx.getEnvironment();
        } finally {
            ctx.close();
        }
    }

    @Test
    void bothSwitchesAreOffInBaseLocalAndTestProfiles() {
        for (String profile : new String[] {"default", "local", "test"}) {
            Environment e = resolve(profile);
            assertThat(e.getProperty("app.profile-image.cleanup.enabled", Boolean.class)).as(profile).isFalse();
            assertThat(e.getProperty("app.maintenance.enabled", Boolean.class)).as(profile).isFalse();
            // 기존 사진 정리 판정 값(유예 1일·검사 상한)은 그대로다
            assertThat(e.getProperty("app.profile-image.orphan-grace")).as(profile).isEqualTo("1d");
            assertThat(e.getProperty("app.profile-image.cleanup-max-files", Integer.class)).as(profile).isEqualTo(10000);
        }
    }

    private record Jobs(ImportFileCleaner uploads, AccountTokenCleanupJob accountTokens,
                        IdempotencyCleanupJob idempotency, ProfileImageOrphanCleaner photos) {
    }

    private static ApplicationContextRunner runner(Jobs jobs) {
        return new ApplicationContextRunner()
                .withUserConfiguration(MaintenanceConfig.class)
                .withBean(DeadEventRecoverySweep.class, () -> mock(DeadEventRecoverySweep.class))
                .withBean(ForecastSafetyBatch.class, () -> mock(ForecastSafetyBatch.class))
                .withBean(IdempotencyCleanupJob.class, jobs::idempotency)
                .withBean(ImportFileCleaner.class, jobs::uploads)
                .withBean(OutboxRetentionJob.class, () -> mock(OutboxRetentionJob.class))
                .withBean(SnapshotRetentionJob.class, () -> mock(SnapshotRetentionJob.class))
                .withBean(AccountTokenCleanupJob.class, jobs::accountTokens)
                .withBean(ProfileImageOrphanCleaner.class, jobs::photos)
                .withBean(ProfileImageProperties.class,
                        () -> new ProfileImageProperties("build/unused-photo-dir", Duration.ofDays(1), 10000));
    }

    private static Jobs jobs() {
        return new Jobs(mock(ImportFileCleaner.class), mock(AccountTokenCleanupJob.class), mock(IdempotencyCleanupJob.class),
                mock(ProfileImageOrphanCleaner.class));
    }

    /** 일정 진입 메서드를 부르고 전용 실행기를 닫아(작업 완료 대기) 실제로 무엇이 실행됐는지 본다 */
    private static void fireAndDrain(MaintenanceScheduler s) {
        s.uploads();
        s.idempotency();
        s.accountTokens();
        s.profileImages();
        s.close();
    }

    @Test
    void maintenanceOffAndCleanupOffCreatesNoSchedulerSoNothingRunsAutomatically() {
        Jobs jobs = jobs();
        runner(jobs).withPropertyValues("app.maintenance.enabled=false", "app.profile-image.cleanup.enabled=false")
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(MaintenanceScheduler.class));
        verify(jobs.photos(), never()).purge(anyInt());
    }

    @Test
    void maintenanceOffAndCleanupOnStillCreatesNoSchedulerSoPhotoCleanupNeverRunsAutomatically() {
        Jobs jobs = jobs();
        runner(jobs).withPropertyValues("app.maintenance.enabled=false", "app.profile-image.cleanup.enabled=true")
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(MaintenanceScheduler.class));
        verify(jobs.photos(), never()).purge(anyInt());
    }

    /** 핵심 회귀(A안): 기존 유지보수만 켜면 기존 작업은 그대로 돌고 사진 고아 정리는 넣지도 실행하지도 않는다 */
    @Test
    void maintenanceOnAndCleanupOffKeepsTheExistingJobsButNeverRunsPhotoCleanup() {
        Jobs jobs = jobs();
        runner(jobs).withPropertyValues("app.maintenance.enabled=true", "app.profile-image.cleanup.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(MaintenanceScheduler.class);
                    MaintenanceScheduler s = ctx.getBean(MaintenanceScheduler.class);
                    s.profileImages();
                    assertThat(s.isRunning("profileImages")).as("photo cleanup is not even queued").isFalse();
                    fireAndDrain(s);
                });
        verify(jobs.uploads(), times(1)).purge(10000);
        verify(jobs.idempotency(), times(1)).runOnce(anyInt(), anyInt(), any());
        verify(jobs.accountTokens(), times(1)).runOnce(anyInt(), anyInt(), any());
        verify(jobs.photos(), never()).purge(anyInt());
    }

    @Test
    void maintenanceOnAndCleanupOnRunsPhotoCleanupWithTheConfiguredLimit() {
        Jobs jobs = jobs();
        runner(jobs).withPropertyValues("app.maintenance.enabled=true", "app.profile-image.cleanup.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(MaintenanceScheduler.class);
                    fireAndDrain(ctx.getBean(MaintenanceScheduler.class));
                });
        verify(jobs.uploads(), times(1)).purge(10000);
        verify(jobs.photos(), times(1)).purge(10000);
    }

    /** 스위치가 없으면(설정 누락) 꺼진 것으로 본다(fail-closed) */
    @Test
    void aMissingCleanupSwitchMeansOff() {
        Jobs jobs = jobs();
        runner(jobs).withPropertyValues("app.maintenance.enabled=true")
                .run(ctx -> fireAndDrain(ctx.getBean(MaintenanceScheduler.class)));
        verify(jobs.uploads(), times(1)).purge(10000);
        verify(jobs.photos(), never()).purge(anyInt());
    }
}
