package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 정리 작업 (P5 5-8 M9·M11·M12): 멱등성 키 실행당 반복 상한(기존 purgeExpired 그대로), PUBLISHED 30일·보호 조건·손상된 계보 JSON·
 * 배치 상한, 스냅샷 12개월 경계(현재·직전·미래 월, 프로필 없음, V4 이전 NULL)와 프로필 변경 경쟁.
 */
class CleanupJobsIntegrationTest extends MaintenanceTestSupport {

    @Autowired private IdempotencyCleanupJob idempotency;
    @Autowired private OutboxRetentionJob retention;
    @Autowired private SnapshotRetentionJob snapshots;

    @Test
    void idempotencyCleanupStopsAtTheBatchCapAndContinuesOnTheNextRun() {
        long u = user("i@example.com");
        for (int i = 0; i < 25; i++) {
            jdbcTemplate.update("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body, created_at,
                        expires_at) VALUES (?, ?, ?, 201, '{}', ?, ?)""", u, "k" + i, "a".repeat(64),
                    Timestamp.from(T0.minus(Duration.ofDays(2))), Timestamp.from(T0.minus(Duration.ofDays(1))));
        }
        jdbcTemplate.update("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body, created_at,
                    expires_at) VALUES (?, 'live', ?, 201, '{}', ?, ?)""", u, "b".repeat(64), Timestamp.from(T0),
                Timestamp.from(T0.plus(Duration.ofHours(1))));
        IdempotencyCleanupJob.RunResult first = idempotency.runOnce(10, 2, () -> true);
        assertThat(first.batches()).isEqualTo(2);
        assertThat(first.deleted()).isEqualTo(20);                                       // 실행당 최대 2배치
        IdempotencyCleanupJob.RunResult second = idempotency.runOnce(10, 2, () -> true);
        assertThat(second.deleted()).isEqualTo(5);
        assertThat(second.batches()).isEqualTo(1);                                       // 짧은 배치에서 끝
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isEqualTo(1);         // 만료 전 키는 남는다
        assertThat(idempotency.runOnce(10, 2, () -> false).batches()).isZero();          // 시간 예산 없음
    }

    // ================================================================== PUBLISHED

    private UUID published(long u, String payload, Instant publishedAt) {
        UUID id = event(u, "ClassificationRequested", "PUBLISHED", payload);
        jdbcTemplate.update("UPDATE outbox_events SET published_at = ? WHERE event_id = ?", Timestamp.from(publishedAt), id);
        return id;
    }

    private boolean exists(UUID id) {
        return count("SELECT count(*) FROM outbox_events WHERE event_id = ?", id) == 1;
    }

    private void recoveryRow(UUID root, long u, String status, UUID active) {
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    active_event_id, attempt, status, failed_at, failed_at_source, hold_reason, forecast_result,
                    root_recovered_at, completed_at, created_at, updated_at)
                VALUES (?, ?, 'ClassificationRequested', 'ClassificationRequested', ?, ?, 1, ?, now(), 'RECORDED',
                    CASE WHEN ? = 'MANUAL' THEN 'X' END, CASE WHEN ? = 'COMPLETED' THEN 'SAVED' END,
                    CASE WHEN ? = 'COMPLETED' THEN now() END, CASE WHEN ? = 'COMPLETED' THEN now() END, now(), now())""",
                root, u, root, active, status, status, status, status, status);
    }

    @Test
    void publishedEventsOlderThanThirtyDaysAreDeletedExceptProtectedLineage() {
        long u = user("o@example.com");
        Instant old = T0.minus(Duration.ofDays(31));
        UUID plain = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", old);
        UUID boundary = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", T0.minus(Duration.ofDays(30)));
        UUID young = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", T0.minus(Duration.ofDays(30)).plusNanos(1000));
        UUID deadDone = event(u, "ClassificationRequested", "DEAD", "{}");
        recoveryRow(deadDone, u, "COMPLETED", null);
        UUID doneChain = published(u, "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"" + deadDone
                + "\",\"recovery_of\":\"" + deadDone + "\",\"attempt\":1}}}", old);
        UUID deadOpen = event(u, "ClassificationRequested", "DEAD", "{}");
        recoveryRow(deadOpen, u, "MANUAL", null);
        UUID openChain = published(u, "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"" + deadOpen
                + "\",\"recovery_of\":\"" + deadOpen + "\",\"attempt\":1}}}", old);
        UUID broken = published(u, "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"not-a-uuid\",\"attempt\":\"x\"}}}",
                old);                                                                    // 손상된 계보: 문장이 실패하지 않고 보호
        UUID scalarRelay = published(u, "{\"_relay\":\"oops\"}", old);
        UUID parent = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", old);
        event(u, "AnomalyCheckRequested", "DEAD", "{\"_relay\":{\"parent_event_id\":\"" + parent + "\"}}");
        UUID origin = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", old);
        event(u, "ClassificationRequested", "DEAD", "{\"_relay\":{\"rescheduled_from\":\"" + origin + "\"}}");
        UUID activeOld = published(u, "{\"trigger\":\"MANUAL_CREATED\"}", old);
        UUID deadActive = event(u, "ClassificationRequested", "DEAD", "{}");
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    active_event_id, attempt, status, failed_at, failed_at_source, created_at, updated_at)
                VALUES (?, ?, 'ClassificationRequested', 'ClassificationRequested', ?, ?, 1, 'IN_PROGRESS', now(),
                    'RECORDED', now(), now())""", deadActive, u, deadActive, activeOld);   // 활성 이벤트 보호 fixture
        UUID pendingOld = event(u, "ClassificationRequested", "PENDING", "{}");
        jdbcTemplate.update("UPDATE outbox_events SET created_at = ? WHERE event_id = ?", Timestamp.from(old), pendingOld);

        OutboxRetentionJob.RunResult r = retention.runOnce(Duration.ofDays(30), 1000, 50, () -> true);
        assertThat(r.failed()).isFalse();
        assertThat(exists(plain)).isFalse();
        assertThat(exists(boundary)).isFalse();                                          // 정확히 30일: 지운다
        assertThat(exists(doneChain)).isFalse();                                         // 완료된 root의 계보
        assertThat(exists(scalarRelay)).isFalse();                                       // 계보 메타데이터가 아님
        assertThat(exists(young)).isTrue();
        assertThat(exists(openChain)).isTrue();
        assertThat(exists(broken)).isTrue();
        assertThat(exists(parent)).isTrue();
        assertThat(exists(origin)).isTrue();
        assertThat(exists(activeOld)).isTrue();
        assertThat(exists(pendingOld)).isTrue();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE status = 'DEAD'")).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(3);
    }

    @Test
    void publishedCleanupRespectsTheBatchCap() {
        long u = user("q@example.com");
        for (int i = 0; i < 5; i++) {
            published(u, "{}", T0.minus(Duration.ofDays(40)));
        }
        OutboxRetentionJob.RunResult r = retention.runOnce(Duration.ofDays(30), 2, 2, () -> true);
        assertThat(r.deleted()).isEqualTo(4);
        assertThat(r.batches()).isEqualTo(2);
        assertThat(retention.runOnce(Duration.ofDays(30), 2, 2, () -> true).deleted()).isEqualTo(1);
    }

    // ================================================================== 스냅샷

    private List<String> months(long u) {
        return jdbcTemplate.queryForList("SELECT to_char(target_month, 'YYYY-MM') FROM monthly_pattern_snapshots "
                + "WHERE user_id = ? ORDER BY target_month", String.class, u);
    }

    @Test
    void snapshotsOlderThanTwelveMonthsBeforeTheProfileMonthAreDeletedAndOthersKept() {
        long u = user("sn@example.com");
        profile(u, "2019-10-15");
        for (String m : List.of("2018-08", "2018-09", "2018-10", "2019-09", "2019-10", "2020-03")) {
            snapshot(u, m, m + "-05", T0.minus(Duration.ofDays(400)));                    // 오래 전에 생성돼도 기준은 대상 월
        }
        snapshot(u, "2018-07", "2018-07-05", 0, 0, 0, T0, false, "[]");                  // V4 이전 NULL도 같은 기준
        long noProfile = user("np@example.com");
        snapshot(noProfile, "2010-01", "2010-01-05", T0);
        SnapshotRetentionJob.RunResult r = snapshots.runOnce(1000, () -> true);
        assertThat(months(u)).containsExactly("2018-10", "2019-09", "2019-10", "2020-03");   // 12개월 전 달·직전·현재·미래 보존
        assertThat(r.deleted()).isEqualTo(3);
        assertThat(months(noProfile)).containsExactly("2010-01");
        assertThat(SnapshotRetentionJob.cutoff(LocalDate.parse("2019-10-15"))).isEqualTo(LocalDate.parse("2018-10-01"));
        // 기준일을 앞으로 옮기면 그만큼 더 지운다
        jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2020-12-01' WHERE user_id = ?", u);
        snapshots.runOnce(1000, () -> true);
        assertThat(months(u)).containsExactly("2020-03");
    }

    @Test
    void aProfileChangeDuringCleanupIsWaitedForAndTheNewAsOfDecides() throws Exception {
        long u = user("race@example.com");
        profile(u, "2019-10-15");
        snapshot(u, "2018-09", "2018-09-05", T0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch updated = new CountDownLatch(1);
            CountDownLatch commit = new CountDownLatch(1);
            Future<?> change = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2018-01-10', version = version + 1 "
                        + "WHERE user_id = ?", u);                                       // 기준일을 과거로
                updated.countDown();
                try {
                    commit.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            updated.await(10, TimeUnit.SECONDS);
            Future<SnapshotRetentionJob.RunResult> clean = pool.submit(() -> snapshots.runOnce(1000, () -> true));
            for (int i = 0; i < 200 && count("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND wait_event_type = 'Lock'") == 0; i++) {
                Thread.sleep(25);
            }
            commit.countDown();
            change.get(10, TimeUnit.SECONDS);
            clean.get(30, TimeUnit.SECONDS);
            assertThat(months(u)).containsExactly("2018-09");                            // 새 기준(2018-01)으로는 보존 대상
        } finally {
            pool.shutdownNow();
        }
    }
}
