package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.recovery.DeadEventRecoverySweep;

/**
 * PUBLISHED 정리와 복구 계보의 경쟁 (P5 5-8 보완 확인). 기존 {@code CleanupJobsIntegrationTest}·
 * {@code RecoveryAwaitingConcurrencyIntegrationTest}가 정적 보호 규칙과 실제 복구 뒤 정리를 보고, 여기서는 커밋되지 않은 참조와
 * 동시 실행을 본다. 경쟁은 다른 연결의 열린 트랜잭션으로 만든다(우연한 타이밍에 기대지 않는다).
 */
class OutboxRetentionConcurrencyIntegrationTest extends MaintenanceTestSupport {

    @Autowired private OutboxRetentionJob retention;
    @Autowired private DeadEventRecoverySweep sweep;

    private static final Instant OLD = T0.minus(Duration.ofDays(31));

    private UUID published(long u, String payload) {
        UUID id = event(u, "ClassificationRequested", "PUBLISHED", payload);
        jdbcTemplate.update("UPDATE outbox_events SET published_at = ? WHERE event_id = ?", Timestamp.from(OLD), id);
        return id;
    }

    private boolean exists(UUID id) {
        return count("SELECT count(*) FROM outbox_events WHERE event_id = ?", id) == 1;
    }

    private OutboxRetentionJob.RunResult purge() {
        return retention.runOnce(Duration.ofDays(30), 1000, 50, () -> true);
    }

    @Test
    void anUncommittedNewRecoveryReferenceIsSkippedAndThenProtectedOrReleasedByItsOutcome() throws Exception {
        long u = user("n@example.com");
        UUID dead = event(u, "ClassificationRequested", "DEAD", "{}");
        UUID referenced = published(u, "{}");
        UUID plain = published(u, "{}");
        for (boolean commit : new boolean[] {true, false}) {
            UUID root = commit ? dead : event(u, "ClassificationRequested", "DEAD", "{}");
            UUID target = commit ? referenced : published(u, "{}");
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage,
                            current_dead_event_id, active_event_id, attempt, status, failed_at, failed_at_source,
                            created_at, updated_at)
                        VALUES (?, ?, 'ClassificationRequested', 'ClassificationRequested', ?, ?, 1, 'IN_PROGRESS', now(),
                            'RECORDED', now(), now())""")) {
                    ps.setObject(1, root);
                    ps.setLong(2, u);
                    ps.setObject(3, root);
                    ps.setObject(4, target);
                    ps.executeUpdate();                                                  // FK 확인이 target에 KEY SHARE
                }
                OutboxRetentionJob.RunResult r = purge();                                // 기다리지 않고 건너뛴다
                assertThat(r.failed()).isFalse();
                assertThat(exists(target)).isTrue();
                if (commit) {
                    c.commit();
                } else {
                    c.rollback();
                }
            }
            assertThat(purge().failed()).isFalse();
            assertThat(exists(target)).isEqualTo(commit);                               // 커밋: 활성 이벤트 보호 / 롤백: 정리
        }
        assertThat(exists(plain)).isFalse();
        assertThat(count("SELECT count(*) FROM outbox_events WHERE status = 'DEAD'")).isEqualTo(2);
    }

    @Test
    void anUncommittedActiveEventChangeIsSkippedAndTheCommittedActiveEventIsKept() throws Exception {
        long u = user("a@example.com");
        UUID dead = event(u, "ClassificationRequested", "DEAD", "{}");
        UUID active = event(u, "ClassificationRequested", "PENDING", "{}");
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    active_event_id, attempt, status, failed_at, failed_at_source, created_at, updated_at)
                VALUES (?, ?, 'ClassificationRequested', 'ClassificationRequested', ?, ?, 1, 'IN_PROGRESS', now(),
                    'RECORDED', now(), now())""", dead, u, dead, active);
        UUID next = published(u, "{}");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE outbox_recoveries SET active_event_id = ? WHERE root_event_id = ?")) {
                ps.setObject(1, next);
                ps.setObject(2, dead);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThat(purge().failed()).isFalse();
            assertThat(exists(next)).isTrue();
            c.commit();
        }
        assertThat(purge().failed()).isFalse();
        assertThat(exists(next)).isTrue();
        assertThat(exists(active)).isTrue();                                             // PENDING은 지우지 않는다
    }

    @Test
    void malformedLineageShapesNeverFailTheStatementAndAreKept() {
        long u = user("j@example.com");
        UUID string = published(u, "{\"_relay\": {\"recovery\": \"x\"}}");
        UUID array = published(u, "{\"_relay\": {\"recovery\": [1, 2]}}");
        UUID number = published(u, "{\"_relay\": {\"recovery\": {\"root_dead_event_id\": 5}}}");
        UUID nullRoot = published(u, "{\"_relay\": {\"recovery\": {\"root_dead_event_id\": null}}}");
        UUID plain = published(u, "{\"trigger\": \"MANUAL_CREATED\"}");
        OutboxRetentionJob.RunResult r = purge();
        assertThat(r.failed()).isFalse();
        for (UUID id : List.of(string, array, number, nullRoot)) {
            assertThat(exists(id)).as("event %s", id).isTrue();                          // 확인되지 않은 계보는 보호
        }
        assertThat(exists(plain)).isFalse();
    }

    @Test
    void theRecoverySweepAndPublishedCleanupRunningTogetherKeepEveryDeadParentAndRegisterEveryRoot() throws Exception {
        List<UUID> deads = new ArrayList<>();
        List<UUID> parents = new ArrayList<>();
        List<UUID> plain = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long u = user("c" + i + "@example.com");
            UUID parent = published(u, "{}");
            parents.add(parent);
            deads.add(event(u, "AnomalyCheckRequested", "DEAD", "{\"_relay\": {\"parent_event_id\": \"" + parent + "\"}}"));
            for (int k = 0; k < 10; k++) {
                plain.add(published(u, "{}"));
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> f = new ArrayList<>();
            for (int k = 0; k < 2; k++) {
                f.add(pool.submit(() -> {
                    go.await();
                    return sweep.runOnce(500, 0, 0);                                     // 발견(복구 참조 생성)
                }));
                f.add(pool.submit(() -> {
                    go.await();
                    OutboxRetentionJob.RunResult r = retention.runOnce(Duration.ofDays(30), 7, 100, () -> true);
                    assertThat(r.failed()).isFalse();
                    return r;
                }));
            }
            go.countDown();
            for (Future<?> x : f) {
                x.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(purge().failed()).isFalse();
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(deads.size());   // root 하나씩
        for (UUID d : deads) {
            assertThat(exists(d)).isTrue();                                              // DEAD는 지우지 않는다
        }
        for (UUID p : parents) {
            assertThat(exists(p)).isTrue();                                              // DEAD의 직계 부모는 보호
        }
        for (UUID p : plain) {
            assertThat(exists(p)).isFalse();
        }
    }
}
