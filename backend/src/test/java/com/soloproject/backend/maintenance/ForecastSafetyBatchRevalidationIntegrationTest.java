package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 안전 배치 재검증 (P5 5-8 보완 B): SQL 열로는 최신·유효해 보이지만 5-7 {@code SnapshotSelector}가 무효로 보는 스냅샷
 * (고정비 일정 JSON, 필수 JSON 필드, 값 범위)도 갱신 대상이 된다. 정상 스냅샷은 그대로 두고, 선행 조건·반복 방지·복구 한도는 그대로다.
 */
class ForecastSafetyBatchRevalidationIntegrationTest extends MaintenanceTestSupport {

    private static final ForecastSafetyBatch.Limits ALL = new ForecastSafetyBatch.Limits(2000, 500, 200);
    private static final String VALID = "[{\"name\": \"Rent\", \"amount\": 500000, \"billing_day\": 5}]";

    @Autowired private ForecastSafetyBatch batch;

    private long eligible(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u);
        return u;
    }

    /** 다른 조건은 모두 최신(세 버전 일치, 기준일 일치, V4 값 있음, 1일 전 생성) */
    private void currentSnapshot(long u, String schedule) {
        snapshot(u, "2019-10", "2019-10-15", 0, 0, 0, T0.minus(Duration.ofDays(1)), true, schedule);
    }

    private List<String> reasons(long u) {
        return jdbcTemplate.queryForList("SELECT payload ->> 'reason' FROM outbox_events WHERE user_id = ? "
                + "AND payload ->> 'trigger' = 'SAFETY_BATCH' ORDER BY id", String.class, u);
    }

    private ForecastSafetyBatch.RunResult run() {
        return batch.runOnce(ALL, 0, () -> true);
    }

    @Test
    void aSnapshotBrokenOnlyInItsFixedScheduleIsRefreshedWhileValidOnesAreLeftAlone() {
        long onlyJson = eligible("j@example.com");
        currentSnapshot(onlyJson, "{\"Rent\": 500000}");                                 // 배열이 아님
        long negative = eligible("n@example.com");
        currentSnapshot(negative, "[{\"name\": \"Rent\", \"amount\": -1, \"billing_day\": 5}]");
        long missingField = eligible("m@example.com");
        currentSnapshot(missingField, "[{\"name\": \"Rent\", \"amount\": 500000}]");     // billing_day 없음
        long wrongType = eligible("t@example.com");
        currentSnapshot(wrongType, "[{\"name\": 7, \"amount\": 500000, \"billing_day\": 5}]");
        long badDay = eligible("d@example.com");
        currentSnapshot(badDay, "[{\"name\": \"Rent\", \"amount\": 500000, \"billing_day\": 32}]");
        long badValue = eligible("v@example.com");
        currentSnapshot(badValue, VALID);
        jdbcTemplate.update("UPDATE monthly_pattern_snapshots SET basis_months = 2 WHERE user_id = ?", badValue);
        long valid = eligible("ok@example.com");
        currentSnapshot(valid, VALID);
        long emptySchedule = eligible("e@example.com");
        currentSnapshot(emptySchedule, "[]");                                            // 고정비 없음도 정상

        ForecastSafetyBatch.RunResult r = run();
        for (long u : List.of(onlyJson, negative, missingField, wrongType, badDay, badValue)) {
            assertThat(reasons(u)).as("user %d", u).containsExactly("SNAPSHOT_INVALID");   // 28일 전이어도 무효면 갱신
        }
        assertThat(reasons(valid)).isEmpty();
        assertThat(reasons(emptySchedule)).isEmpty();
        assertThat(r.created()).isEqualTo(6);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE user_id IN (?, ?)", valid, emptySchedule))
                .isZero();
    }

    @Test
    void aBrokenSnapshotIsNotTreatedAsCurrentAndIsNotRequestedAgainInTheSameState() {
        long u = eligible("r@example.com");
        currentSnapshot(u, "[{\"name\": \"Rent\"}]");
        run();
        assertThat(reasons(u)).containsExactly("SNAPSHOT_INVALID");
        // 요청이 처리됐지만 스냅샷이 그대로인 경우: 28일 안에는 같은 상태로 다시 만들지 않는다
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = now() WHERE user_id = ?", u);
        clock.advance(Duration.ofDays(1));
        assertThat(run().created()).isZero();
        assertThat(reasons(u)).hasSize(1);
        // 그동안에도 갱신 필요 판정은 계속 "무효"다 (정상으로 바꾸지 않는다)
        assertThat(batch.needsRefreshUnlocked(u)).isTrue();
        clock.advance(Duration.ofDays(28));
        run();
        assertThat(reasons(u)).hasSize(2);
    }

    @Test
    void unresolvedDeadEventsAndOpenRecoveriesStillBlockARefreshOfABrokenSnapshot() {
        long unswept = eligible("u@example.com");
        currentSnapshot(unswept, "[1]");
        event(unswept, "ForecastRequested", "DEAD", "{\"trigger\":\"PROFILE_UPDATED\",\"profile_version\":0}");
        long manual = eligible("x@example.com");
        currentSnapshot(manual, "[1]");
        UUID dead = event(manual, "AnomalyCheckRequested", "DEAD", "{\"trigger\":\"USER_OVERRIDE\"}");
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    status, failed_at, failed_at_source, hold_reason, created_at, updated_at)
                VALUES (?, ?, 'AnomalyCheckRequested', 'AnomalyCheckRequested', ?, 'MANUAL', now(), 'RECORDED',
                    'INPUT_TOO_LARGE', now(), now())""", dead, manual, dead);
        long queued = eligible("q@example.com");
        currentSnapshot(queued, "[1]");
        event(queued, "ClassificationRequested", "PENDING", "{\"trigger\":\"MANUAL_CREATED\"}");
        long ok = eligible("ok@example.com");
        currentSnapshot(ok, "[1]");

        run();
        for (long u : List.of(unswept, manual, queued)) {
            assertThat(reasons(u)).as("user %d", u).isEmpty();
        }
        assertThat(reasons(ok)).containsExactly("SNAPSHOT_INVALID");
    }

    @Test
    void brokenSnapshotsBehindHealthyAndRepeatedlyExcludedUsersAreReachedWithinTheInspectLimit() {
        Set<Long> broken = new HashSet<>();
        Set<Long> healthy = new HashSet<>();
        for (int i = 0; i < 6; i++) {                                                    // 1차 후보: 매일 관측 부족으로 빠진다
            long u = user("p" + i + "@example.com");
            profile(u, "2019-10-15");
        }
        for (int i = 0; i < 8; i++) {
            long u = eligible("h" + i + "@example.com");
            currentSnapshot(u, VALID);
            healthy.add(u);
        }
        for (int i = 0; i < 2; i++) {                                                    // 가장 뒤쪽 user_id
            long u = eligible("b" + i + "@example.com");
            currentSnapshot(u, "[{\"name\": \"Rent\", \"amount\": \"500000\", \"billing_day\": 5}]");
            broken.add(u);
        }
        ForecastSafetyBatch.Limits small = new ForecastSafetyBatch.Limits(8, 500, 2);    // 재검증 몫 2
        Set<Long> done = new HashSet<>();
        for (int day = 0; day < 30 && done.size() < broken.size(); day++) {
            ForecastSafetyBatch.RunResult r = batch.runOnce(small, 0, () -> true);
            assertThat(r.inspected()).isLessThanOrEqualTo(8);
            done.addAll(jdbcTemplate.queryForList("SELECT DISTINCT user_id FROM outbox_events", Long.class));
            clock.advance(Duration.ofDays(1));
        }
        assertThat(done).containsExactlyInAnyOrderElementsOf(broken);                    // 정상 사용자에게는 이벤트 없음
        assertThat(done).doesNotContainAnyElementsOf(healthy);
    }

    @Test
    void theRevalidationShareKeepsTheTotalInspectLimit() {
        assertThat(ForecastSafetyBatch.revalidationShare(2000)).isEqualTo(500);
        assertThat(ForecastSafetyBatch.revalidationShare(3)).isEqualTo(1);
        assertThat(ForecastSafetyBatch.revalidationShare(0)).isZero();
        for (int i = 0; i < 5; i++) {
            long u = eligible("s" + i + "@example.com");
            currentSnapshot(u, VALID);
        }
        for (int i = 0; i < 5; i++) {
            eligible("m" + i + "@example.com");                                          // 스냅샷 없음
        }
        ForecastSafetyBatch.RunResult r = batch.runOnce(new ForecastSafetyBatch.Limits(4, 500, 10), 0, () -> true);
        assertThat(r.inspected()).isEqualTo(4);                                          // 재검증 1 + 1차 3
        assertThat(r.created()).isEqualTo(3);
    }
}
