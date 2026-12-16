package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * P5 5-9: 유지보수 스케줄러의 실제 Spring 빈 연결 (단위 테스트 {@code MaintenanceSchedulerUnitTest}와 별개).
 * 이 테스트 전용 컨텍스트에서만 {@code app.maintenance.enabled=true}로 켠다(운영·local·test 기본값은 그대로 false). cron 시각을
 * 기다리지 않고 {@code @Scheduled} 진입 메서드를 직접 부른다. 복구 스윕의 fixedDelay 첫 실행이 기동 직후 한 번 돌 수 있어 간격을
 * 1시간으로 둔다(테스트 전용).
 * <ul>
 *   <li>운영 빈 구성과 같은 작업 연결: 스케줄러 빈과 8개 {@code @Scheduled} 작업(cron 7 + fixedDelay 1)이 등록된다
 *       (PY Y2 의도된 변경: 프로필 사진 고아 정리 03:40 추가로 7 → 8, 메서드 이름 {@code …Seven…} → {@code …Eight…}).</li>
 *   <li>전용 실행기({@code maintenance-} 스레드 1개)에서 실행되고, 그동안 기존 relay·ImportWorker 빈이 다른 사용자를 처리한다.</li>
 *   <li>실행 중인 같은 작업은 다시 넣지 않는다. 작업 예외 뒤 같은 작업이 정상으로 다시 돈다. close() 뒤 전용 스레드가 끝난다.</li>
 * </ul>
 * PY Y2 보완 A안(2026-12-16): 사진 고아 정리는 유지보수 스위치와 전용 스위치 {@code app.profile-image.cleanup.enabled}가 둘 다
 * 켜져야 실행되므로, 이 컨텍스트는 두 스위치를 모두 켠다(네 조합 중 "둘 다 켬"). 나머지 조합은
 * {@code ProfileImageCleanupMaintenanceOffY2IntegrationTest}·{@code ProfileImageCleanupMaintenanceOnY2IntegrationTest}·
 * {@code RecoveryWiringConfigTest}·{@code ProfileImageCleanupSwitchY2UnitTest}가 확인한다.
 */
@TestPropertySource(properties = {"app.maintenance.enabled=true", "app.maintenance.recovery.interval=1h",
        "app.profile-image.cleanup.enabled=true"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MaintenanceSchedulerWiringIntegrationTest extends PostgresIntegrationTest {

    @Autowired private ApplicationContext context;
    @Autowired private java.time.Clock clock;
    @Autowired private MaintenanceScheduler scheduler;
    @Autowired private OutboxRelay relay;
    @Autowired private ImportWorker worker;
    @Autowired private OutboxEventRecorder recorder;
    @Autowired private com.soloproject.backend.account.profile.image.ProfileImageProperties profileImageProperties;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class, email);
    }

    private static Set<Thread> maintenanceThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("maintenance-"))
                .filter(Thread::isAlive).collect(Collectors.toSet());
    }

    private void awaitIdle(String job) throws InterruptedException {
        for (int i = 0; i < 400 && scheduler.isRunning(job); i++) {
            Thread.sleep(25);
        }
        assertThat(scheduler.isRunning(job)).as("%s still running", job).isFalse();
    }

    @Test
    void theRealBeansWireEightScheduledJobsOntoTheDedicatedExecutorAndCoexistWithTheRelayAndWorker() throws Exception {
        // 1. 등록: 운영과 같은 @Scheduled 작업 8개(PX X2 accountTokens, PY Y2 profileImages 포함)가 이 스케줄러 빈을 가리킨다
        // Spring 7은 작업을 Task$OutcomeTrackingRunnable로 감싼다: 설명 문자열이 "클래스.메서드"다 (이 컨텍스트의 스케줄러 빈은 하나)
        String prefix = MaintenanceScheduler.class.getName() + ".";
        assertThat(context.getBeansOfType(MaintenanceScheduler.class)).hasSize(1);
        List<ScheduledTask> tasks = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(h -> h.getScheduledTasks().stream())
                .filter(t -> t.getTask().getRunnable().toString().startsWith(prefix))
                .toList();
        Map<String, String> byMethod = tasks.stream().collect(Collectors.toMap(
                t -> t.getTask().getRunnable().toString().substring(prefix.length()),
                t -> t.getTask() instanceof CronTask c ? c.getExpression()
                        : t.getTask() instanceof FixedDelayTask f ? "fixedDelay " + f.getIntervalDuration() : "?"));
        assertThat(byMethod).containsExactlyInAnyOrderEntriesOf(Map.of(
                "recovery", "fixedDelay PT1H", "safetyBatch", "0 0 4 * * *", "idempotency", "0 0 * * * *",
                "uploads", "0 30 3 * * *", "snapshots", "0 30 4 * * *", "published", "0 45 4 * * *",
                "accountTokens", "0 15 * * * *", "profileImages", "0 40 3 * * *"));

        // 2. 실제 작업: 만료된 멱등성 키가 전용 실행기에서 정리된다
        long u = user("wiring-" + UUID.randomUUID() + "@example.com");
        Instant past = clock.instant().minus(Duration.ofDays(3));             // 앱 Clock 기준 이미 만료
        for (int i = 0; i < 5; i++) {
            jdbcTemplate.update("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body, created_at,
                        expires_at) VALUES (?, ?, ?, 201, '{}', ?, ?)""", u, "old-" + i, "a".repeat(64),
                    Timestamp.from(past), Timestamp.from(past.plus(Duration.ofHours(24))));
        }
        scheduler.idempotency();
        awaitIdle("idempotency");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM idempotency_keys", Integer.class)).isZero();
        assertThat(maintenanceThreads()).hasSize(1);                           // 작업자 1개

        // 3. 실행 중 같은 작업을 다시 넣지 않고, 그동안 기존 relay·ImportWorker 빈은 다른 일을 처리한다
        long blocked = user("wiring-blocked-" + UUID.randomUUID() + "@example.com");
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday)
                VALUES (?, 1000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25)""", blocked);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-01-01', DATE '2019-12-31', 1345)""",
                blocked, UUID.randomUUID().toString().replace("-", "").repeat(2));   // 관측 충분, 스냅샷 없음 → 안전 배치 후보
        long other = user("wiring-other-" + UUID.randomUUID() + "@example.com");
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(s ->
                recorder.record(other, "FINANCIAL_PROFILE", other, OutboxEventType.ForecastRequested,
                        Map.of("trigger", "PROFILE_UPDATED", "profile_version", 0)));   // 프로필 없음: HTTP 없이 Skipped
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, blocked);
                ps.executeQuery().close();                                     // 안전 배치가 이 사용자에서 기다리게 한다
            }
            scheduler.safetyBatch();
            for (int i = 0; i < 400 && jdbcTemplate.queryForObject("""
                    SELECT count(*)::int FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'""",
                    Integer.class) == 0; i++) {
                Thread.sleep(25);
            }
            assertThat(scheduler.isRunning("safety")).isTrue();
            scheduler.safetyBatch();                                           // 실행 중: 다시 넣지 않는다
            OutboxRelay.TickResult tick = relay.runOnce();                     // 기존 relay 빈이 다른 사용자 이벤트를 처리
            assertThat(tick.results()).containsExactly(OutboxRelay.Result.PUBLISHED);
            assertThat(worker.drain()).isZero();                               // 워커 빈도 막히지 않는다
            assertThat(scheduler.isRunning("safety")).isTrue();
            blocker.rollback();
        }
        awaitIdle("safety");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND payload ->> 'trigger' = 'SAFETY_BATCH'""",
                Integer.class, blocked)).as("one run, one request").isEqualTo(1);

        // 4. 작업 예외 뒤 같은 작업이 다시 정상으로 돈다
        assertThat(scheduler.submit("uploads", t -> {
            throw new IllegalStateException("boom");
        })).isTrue();
        awaitIdle("uploads");
        scheduler.uploads();                                                   // 실제 업로드 정리 작업 (예외 뒤 다시 들어간다)
        awaitIdle("uploads");
        assertThat(scheduler.submit("uploads", t -> { })).as("flag cleared after failure and after the real run").isTrue();
        awaitIdle("uploads");

        // 4-1. PY Y2: 프로필 사진 고아 정리도 같은 전용 실행기에서 돈다(두 스위치 모두 켬. 테스트 저장 폴더의 합성 파일만, 유예 지난 미참조 파일만 지움)
        java.nio.file.Path photoRoot = java.nio.file.Path.of(profileImageProperties.storageDir()).toAbsolutePath().normalize();
        assertThat(photoRoot.toString().replace('\\', '/')).contains("/build/test-profile-images/");
        java.nio.file.Files.createDirectories(photoRoot);
        java.nio.file.Path orphan = java.nio.file.Files.write(photoRoot.resolve(UUID.randomUUID() + ".jpg"), new byte[] {1, 2, 3});
        java.nio.file.Files.setLastModifiedTime(orphan, java.nio.file.attribute.FileTime.from(clock.instant().minus(Duration.ofDays(2))));
        java.nio.file.Path fresh = java.nio.file.Files.write(photoRoot.resolve(UUID.randomUUID() + ".jpg"), new byte[] {1, 2, 3});
        java.nio.file.Files.setLastModifiedTime(fresh, java.nio.file.attribute.FileTime.from(clock.instant()));
        scheduler.profileImages();
        awaitIdle("profileImages");
        assertThat(java.nio.file.Files.exists(orphan)).isFalse();
        assertThat(java.nio.file.Files.exists(fresh)).isTrue();
        java.nio.file.Files.delete(fresh);

        // 5. 종료: 전용 스레드가 끝난다
        scheduler.close();
        for (int i = 0; i < 200 && !maintenanceThreads().isEmpty(); i++) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(maintenanceThreads()).isEmpty();
    }
}
