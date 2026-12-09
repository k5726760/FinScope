package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * V5 복구 상태 마이그레이션 (P5 5-8 M1). 테스트 전용 DB에서만: V4 → V5 업그레이드(기존 DEAD·PUBLISHED 보존, dead_at은 소급하지
 * 않음, V1~V4 체크섬 그대로), 모든 CHECK의 NULL 경계(AGENTS §8), 복합 FK로 다른 사용자 이벤트 연결 거부, 활성 이벤트 보호(NO ACTION),
 * 사용자 탈퇴 연쇄 삭제.
 */
class V5RecoveryMigrationTest extends PostgresIntegrationTest {

    @Autowired
    private Flyway flyway;

    private static Map<String, Integer> checksums(Flyway f) {
        Map<String, Integer> m = new TreeMap<>();
        for (MigrationInfo info : f.info().applied()) {
            m.put(info.getVersion().toString(), info.getChecksum());
        }
        return m;
    }

    private long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class, email);
    }

    private UUID event(long userId, String status, String deadAt) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    published_at""" + (deadAt == null ? "" : ", dead_at") + """
                ) VALUES (?, 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', ?,
                    CASE WHEN ? = 'PUBLISHED' THEN now() END""" + (deadAt == null ? "" : ", ?::timestamptz") + ")",
                deadAt == null ? new Object[] {id, userId, status, status} : new Object[] {id, userId, status, status, deadAt});
        return id;
    }

    @Test
    void v5UpgradeKeepsExistingEventsAndChecksumsAndDoesNotBackfillDeadAt() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v4 = Flyway.configure().configuration(flyway.getConfiguration()).target("4").load();
        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        v4.migrate();
        Map<String, Integer> before = checksums(v4);
        long u = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('v4@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        for (String status : List.of("PUBLISHED", "DEAD")) {
            jdbcTemplate.update("""
                    INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                        retry_count, last_error, published_at, created_at, next_retry_at)
                    VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}',
                        ?, 5, 'SERVER_ERROR:500', CASE WHEN ? = 'PUBLISHED' THEN TIMESTAMPTZ '2026-11-01 00:00:00+09' END,
                        TIMESTAMPTZ '2026-10-01 00:00:00+09', TIMESTAMPTZ '2026-10-02 00:00:00+09')""", u, status, status);
        }
        List<String> rowsBefore = jdbcTemplate.queryForList("SELECT row(o.*)::text FROM outbox_events o ORDER BY id",
                String.class);

        flyway.migrate();
        flyway.validate();

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(checksums(flyway)).containsAllEntriesOf(before).containsKey("5");
        // 기존 컬럼 값 그대로, dead_at은 NULL (created_at·next_retry_at으로 소급하지 않는다)
        List<String> rowsAfter = jdbcTemplate.queryForList("""
                SELECT row(o.id, o.event_id, o.aggregate_type, o.aggregate_id, o.user_id, o.event_type, o.payload, o.status,
                           o.claim_token, o.locked_until, o.retry_count, o.next_retry_at, o.last_error, o.created_at,
                           o.published_at)::text FROM outbox_events o ORDER BY id""", String.class);
        assertThat(rowsAfter).isEqualTo(rowsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE dead_at IS NOT NULL",
                Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'public' "
                + "AND indexname IN ('idx_outbox_dead', 'idx_recovery_due', 'idx_recovery_open', 'pk_outbox_recoveries', "
                + "'uq_outbox_event_user', 'uq_recovery_current_dead', 'uq_recovery_active') ORDER BY 1", String.class))
                .hasSize(7);
    }

    // ================================================================== 제약

    private void insert(Map<String, Object> cols) {
        List<String> names = new ArrayList<>(cols.keySet());
        String sql = "INSERT INTO outbox_recoveries (" + String.join(", ", names) + ") VALUES ("
                + String.join(", ", names.stream().map(n -> "?").toList()) + ")";
        jdbcTemplate.update(sql, cols.values().toArray());
    }

    private Map<String, Object> waiting(UUID root, long userId) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        Timestamp now = Timestamp.from(Instant.parse("2026-11-27T00:00:00Z"));
        m.put("root_event_id", root);
        m.put("user_id", userId);
        m.put("root_stage", "ClassificationRequested");
        m.put("current_stage", "ClassificationRequested");
        m.put("current_dead_event_id", root);
        m.put("status", "WAITING");
        m.put("failed_at", now);
        m.put("failed_at_source", "RECORDED");
        m.put("next_attempt_at", now);
        m.put("created_at", now);
        m.put("updated_at", now);
        return m;
    }

    private void rejects(Map<String, Object> cols) {
        assertThatThrownBy(() -> insert(cols)).as(cols.toString()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void everyStateCheckRejectsWrongAndNullCombinations() {
        long u = user("c@example.com");
        UUID dead = event(u, "DEAD", "2026-11-27T00:00:00Z");
        insert(waiting(dead, u));                                                       // 정상 WAITING
        jdbcTemplate.update("DELETE FROM outbox_recoveries");

        List<java.util.function.Consumer<Map<String, Object>>> bad = List.of(
                m -> m.put("next_attempt_at", null),                                     // WAITING은 다음 시각 필수
                m -> m.put("status", null),
                m -> m.put("status", "DONE"),
                m -> m.put("root_stage", "Other"),
                m -> m.put("current_stage", null),
                m -> m.put("attempt", (short) 4),
                m -> m.put("attempt", (short) -1),
                m -> m.put("forecast_requests", (short) 3),
                m -> m.put("failed_at_source", "GUESSED"),
                m -> m.put("failed_at", null),
                m -> m.put("forecast_result", "SAVED"),                                  // WAITING에는 결과 없음
                m -> m.put("forecast_result", "MAYBE"),
                m -> { m.put("await_ledger_version", 1L); },                             // 세 값은 함께
                m -> { m.put("await_ledger_version", -1L); m.put("await_analysis_version", 0L);
                       m.put("await_profile_version", 0L); },
                m -> { m.put("status", "IN_PROGRESS"); m.put("next_attempt_at", null); m.put("attempt", (short) 1); },  // 활성 없음
                m -> { m.put("status", "COMPLETED"); m.put("next_attempt_at", null); m.put("completed_at",
                        Timestamp.from(Instant.now())); m.put("forecast_result", "SAVED"); },   // SAVED인데 root 복구 없음
                m -> { m.put("status", "COMPLETED"); m.put("next_attempt_at", null); m.put("forecast_result", null);
                       m.put("completed_at", Timestamp.from(Instant.now())); m.put("root_recovered_at",
                        Timestamp.from(Instant.now())); },
                m -> { m.put("status", "EXHAUSTED"); m.put("next_attempt_at", null); m.put("attempt", (short) 2);
                       m.put("hold_reason", "X"); },
                m -> { m.put("status", "MANUAL"); m.put("next_attempt_at", null); },      // 사유 필수
                m -> { m.put("status", "AWAITING_FORECAST"); m.put("attempt", (short) 1); m.put("awaiting_since",
                        Timestamp.from(Instant.now())); });                              // 버전·FORECAST 단계 없음
        for (var edit : bad) {
            Map<String, Object> m = waiting(dead, u);
            edit.accept(m);
            rejects(m);
        }
        // 정상 조합 몇 가지
        Map<String, Object> na = waiting(dead, u);
        na.put("status", "COMPLETED");
        na.put("next_attempt_at", null);
        na.put("completed_at", Timestamp.from(Instant.now()));
        na.put("forecast_result", "NOT_APPLICABLE");                                     // root 복구 없이도 NOT_APPLICABLE 가능
        insert(na);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_recoveries", Integer.class)).isEqualTo(1);
        // outbox_events.dead_at은 DEAD에만
        assertThatThrownBy(() -> event(u, "PENDING", "2026-11-27T00:00:00Z"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void foreignKeysTieRowsToTheSameUsersEventsProtectActiveEventsAndCascadeOnUserDeletion() {
        long a = user("a@example.com");
        long b = user("b@example.com");
        UUID deadA = event(a, "DEAD", null);
        UUID deadB = event(b, "DEAD", null);
        Map<String, Object> m = waiting(deadA, a);
        m.put("current_dead_event_id", deadB);                                           // 다른 사용자의 이벤트
        rejects(m);
        Map<String, Object> other = waiting(deadB, a);                                   // root가 다른 사용자 것
        rejects(other);
        Map<String, Object> missing = waiting(UUID.randomUUID(), a);
        rejects(missing);

        UUID active = event(a, "PUBLISHED", null);
        Map<String, Object> ip = waiting(deadA, a);
        ip.put("status", "IN_PROGRESS");
        ip.put("next_attempt_at", null);
        ip.put("attempt", (short) 1);
        ip.put("active_event_id", active);
        insert(ip);
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = ?", active))
                .isInstanceOf(DataIntegrityViolationException.class);                    // 활성 이벤트는 지울 수 없다
        Map<String, Object> dup = waiting(deadB, b);
        dup.put("status", "IN_PROGRESS");
        dup.put("next_attempt_at", null);
        dup.put("attempt", (short) 1);
        dup.put("active_event_id", active);                                              // 다른 사용자의 활성 이벤트
        rejects(dup);

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", a);                         // 탈퇴: 연쇄 삭제
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_recoveries", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id = ?", Integer.class, a))
                .isZero();
    }
}
