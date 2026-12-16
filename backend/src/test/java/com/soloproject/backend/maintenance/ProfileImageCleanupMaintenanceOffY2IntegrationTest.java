package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.account.profile.image.ProfileImageProperties;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * PY Y2 보완 A안(2026-12-16 사용자 승인), 스위치 조합 2: 유지보수 OFF + 사진 고아 정리 ON. 전용 스위치만으로는 유지보수 스케줄러가
 * 만들어지지 않아 사진 고아 정리가 자동 실행되지 않는다. 사진 파일은 이 테스트 컨텍스트의 TEST 임시 폴더
 * ({@code build/test-profile-images/} 아래)에 직접 만든 합성 바이트만 쓴다. 나머지 조합: 둘 다 OFF는 {@code RecoveryWiringConfigTest}·
 * {@code ProfileImageCleanupSwitchY2UnitTest}, 유지보수 ON + 사진 OFF는 {@code ProfileImageCleanupMaintenanceOnY2IntegrationTest},
 * 둘 다 ON은 {@code MaintenanceSchedulerWiringIntegrationTest}.
 */
@TestPropertySource(properties = "app.profile-image.cleanup.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileImageCleanupMaintenanceOffY2IntegrationTest extends PostgresIntegrationTest {

    @Autowired private ApplicationContext context;
    @Autowired private Environment env;
    @Autowired private ProfileImageProperties props;
    @Autowired private Clock clock;

    @Test
    void theCleanupSwitchAloneSchedulesNothingAndAnAgedOrphanStays() throws Exception {
        assertThat(env.getProperty("app.maintenance.enabled", Boolean.class)).isFalse();
        assertThat(env.getProperty("app.profile-image.cleanup.enabled", Boolean.class)).isTrue();

        // 유예(1일)가 지난 미참조 사진 파일: 정리가 실행되면 지워질 파일
        Path root = Path.of(props.storageDir()).toAbsolutePath().normalize();
        assertThat(root.toString().replace('\\', '/')).contains("/build/test-profile-images/");
        Files.createDirectories(root);
        Path orphan = Files.write(root.resolve(UUID.randomUUID() + ".jpg"), new byte[] {1, 2, 3});
        Files.setLastModifiedTime(orphan, FileTime.from(clock.instant().minus(Duration.ofDays(2))));

        assertThat(context.getBeansOfType(MaintenanceScheduler.class)).isEmpty();
        String prefix = MaintenanceScheduler.class.getName() + ".";
        assertThat(context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(h -> h.getScheduledTasks().stream())
                .filter(t -> t.getTask().getRunnable().toString().startsWith(prefix))
                .toList()).isEmpty();
        assertThat(Files.exists(orphan, LinkOption.NOFOLLOW_LINKS)).isTrue();
        Files.delete(orphan);
    }
}
