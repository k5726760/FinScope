package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.account.profile.image.ProfileImageProperties;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * PY Y2 보완 A안(2026-12-16 사용자 승인), 스위치 조합 3(핵심 회귀): 유지보수 ON + 사진 고아 정리 OFF. 기존 유지보수 작업은 그대로
 * 등록·실행되고, 사진 고아 정리 일정은 등록되어 있어도 아무것도 넣지 않는다(유예가 지난 미참조 파일이 그대로 남는다). 사진 파일은 이
 * 테스트 컨텍스트의 TEST 임시 폴더({@code build/test-profile-images/} 아래)에 직접 만든 합성 바이트만 쓴다. cron 시각을 기다리지 않고
 * {@code @Scheduled} 진입 메서드를 직접 부른다. 복구 스윕의 첫 실행이 기동 직후 돌 수 있어 간격을 1시간으로 둔다(테스트 전용).
 */
@TestPropertySource(properties = {"app.maintenance.enabled=true", "app.maintenance.recovery.interval=1h",
        "app.profile-image.cleanup.enabled=false"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileImageCleanupMaintenanceOnY2IntegrationTest extends PostgresIntegrationTest {

    @Autowired private ApplicationContext context;
    @Autowired private MaintenanceScheduler scheduler;
    @Autowired private ProfileImageProperties props;
    @Autowired private Clock clock;

    private void awaitIdle(String job) throws InterruptedException {
        for (int i = 0; i < 400 && scheduler.isRunning(job); i++) {
            Thread.sleep(25);
        }
        assertThat(scheduler.isRunning(job)).as("%s still running", job).isFalse();
    }

    @Test
    void existingJobsStillRunButPhotoCleanupIsNeverQueued() throws Exception {
        // 기존 일정 등록은 그대로(8개, 둘 다 켠 경우와 같다)
        String prefix = MaintenanceScheduler.class.getName() + ".";
        Map<String, String> byMethod = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(h -> h.getScheduledTasks().stream())
                .filter(t -> t.getTask().getRunnable().toString().startsWith(prefix))
                .collect(Collectors.toMap(
                        t -> t.getTask().getRunnable().toString().substring(prefix.length()),
                        t -> t.getTask() instanceof CronTask c ? c.getExpression()
                                : t.getTask() instanceof FixedDelayTask f ? "fixedDelay " + f.getIntervalDuration() : "?"));
        assertThat(byMethod).containsExactlyInAnyOrderEntriesOf(Map.of(
                "recovery", "fixedDelay PT1H", "safetyBatch", "0 0 4 * * *", "idempotency", "0 0 * * * *",
                "uploads", "0 30 3 * * *", "snapshots", "0 30 4 * * *", "published", "0 45 4 * * *",
                "accountTokens", "0 15 * * * *", "profileImages", "0 40 3 * * *"));

        // 기존 작업은 실제로 실행된다: 만료된 멱등성 키 정리, 업로드 정리
        long u = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                "switch-" + UUID.randomUUID() + "@example.com");
        Instant past = clock.instant().minus(Duration.ofDays(3));
        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body, created_at,
                        expires_at) VALUES (?, ?, ?, 201, '{}', ?, ?)""", u, "old-" + i, "a".repeat(64),
                    Timestamp.from(past), Timestamp.from(past.plus(Duration.ofHours(24))));
        }
        scheduler.idempotency();
        awaitIdle("idempotency");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM idempotency_keys", Integer.class)).isZero();
        scheduler.uploads();
        awaitIdle("uploads");

        // 유예(1일)가 지난 미참조 사진 파일: 정리가 실행되면 지워질 파일
        Path root = Path.of(props.storageDir()).toAbsolutePath().normalize();
        assertThat(root.toString().replace('\\', '/')).contains("/build/test-profile-images/");
        Files.createDirectories(root);
        Path orphan = Files.write(root.resolve(UUID.randomUUID() + ".jpg"), new byte[] {1, 2, 3});
        Files.setLastModifiedTime(orphan, FileTime.from(clock.instant().minus(Duration.ofDays(2))));

        // 사진 고아 정리: 넣지 않는다. 전용 실행기(작업자 1, FIFO) 뒤에 표지 작업을 넣어 앞서 들어간 것이 없음을 확인한다
        scheduler.profileImages();
        assertThat(scheduler.isRunning("profileImages")).isFalse();
        assertThat(scheduler.submit("probe", t -> { })).isTrue();
        awaitIdle("probe");
        assertThat(Files.exists(orphan, LinkOption.NOFOLLOW_LINKS)).as("aged orphan kept: photo cleanup is off").isTrue();
        assertThat(scheduler.submit("profileImages", t -> { })).as("no leftover running flag").isTrue();
        awaitIdle("profileImages");
        Files.delete(orphan);
    }
}
