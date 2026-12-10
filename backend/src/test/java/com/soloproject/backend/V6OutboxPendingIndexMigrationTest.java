package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * V6 사용자별 분석 대기 부분 인덱스 (P6-6b). 테스트 전용 DB에서만: V5 → V6 업그레이드(기존 행·V1~V5 체크섬·기존 인덱스 보존,
 * 다시 migrate해도 추가 적용 없음, validate), 인덱스 정의·유효 상태, 실제 바인딩과 generic plan에서 {@code PendingAnalysis} SQL이
 * 이 인덱스를 쓰는지. 빈 스키마 V1~V6 경로는 {@code FlywayMigrationTest}가 검증한다.
 * <p>
 * 2026-12-10 PX X1: V7이 추가되어 업그레이드 검증은 {@code target("6")}으로 V6까지만 적용해 확인하고(검증 항목은 그대로),
 * 마지막에 최신 버전까지 다시 적용해 다른 테스트가 쓰는 스키마로 되돌린다. V6 → V7은 {@code V7UsersTokenVersionMigrationTest}.
 */
class V6OutboxPendingIndexMigrationTest extends PostgresIntegrationTest {

    static final String INDEX = "idx_outbox_user_pending";
    static final String PENDING_SQL = """
            SELECT EXISTS (SELECT 1 FROM outbox_events
                            WHERE user_id = ? AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                              AND status IN ('PENDING', 'PROCESSING'))""";   // PendingAnalysis와 같은 문장
    private static final List<String> V5_OUTBOX_INDEXES = List.of("idx_outbox_dead", "idx_outbox_lease",
            "idx_outbox_pending", "idx_outbox_user_processing", "outbox_events_pkey", "uq_outbox_event_id",
            "uq_outbox_event_user");

    @Autowired
    private Flyway flyway;

    private static Map<String, Integer> checksums(Flyway f) {
        Map<String, Integer> m = new TreeMap<>();
        for (MigrationInfo info : f.info().applied()) {
            m.put(info.getVersion().toString(), info.getChecksum());
        }
        return m;
    }

    private List<String> outboxIndexes() {
        return jdbcTemplate.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'public' "
                + "AND tablename = 'outbox_events' ORDER BY 1", String.class);
    }

    @Test
    void v6UpgradeAddsOnlyThePartialIndexAndKeepsRowsChecksumsAndIndexes() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v5 = Flyway.configure().configuration(flyway.getConfiguration()).target("5").load();
        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        v5.migrate();
        Map<String, Integer> before = checksums(v5);
        assertThat(before).containsOnlyKeys("1", "2", "3", "4", "5");
        assertThat(outboxIndexes()).containsExactlyElementsOf(V5_OUTBOX_INDEXES);
        long u = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('v5@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        for (String status : List.of("PENDING", "PROCESSING", "PUBLISHED", "DEAD")) {
            jdbcTemplate.update("""
                    INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                        claim_token, locked_until, published_at, dead_at)
                    VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested', '{"trigger":"MANUAL_CREATED"}', ?,
                        CASE WHEN ? = 'PROCESSING' THEN gen_random_uuid() END,
                        CASE WHEN ? = 'PROCESSING' THEN now() + interval '2 minutes' END,
                        CASE WHEN ? = 'PUBLISHED' THEN now() END, CASE WHEN ? = 'DEAD' THEN now() END)""",
                    u, status, status, status, status, status);
        }
        List<String> rowsBefore = jdbcTemplate.queryForList("SELECT row(o.*)::text FROM outbox_events o ORDER BY id",
                String.class);
        List<String> constraintsBefore = jdbcTemplate.queryForList("SELECT conrelid::regclass || ' ' || conname || ' ' "
                + "|| pg_get_constraintdef(oid) FROM pg_constraint WHERE connamespace = 'public'::regnamespace ORDER BY 1",
                String.class);

        Flyway v6 = Flyway.configure().configuration(flyway.getConfiguration()).target("6").load();
        v6.migrate();
        v6.validate();

        assertThat(v6.info().pending()).isEmpty();
        Map<String, Integer> after = checksums(v6);
        assertThat(after).containsAllEntriesOf(before).containsOnlyKeys("1", "2", "3", "4", "5", "6");
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '6'",
                Boolean.class)).isTrue();
        assertThat(jdbcTemplate.queryForList("SELECT row(o.*)::text FROM outbox_events o ORDER BY id", String.class))
                .isEqualTo(rowsBefore);
        assertThat(jdbcTemplate.queryForList("SELECT conrelid::regclass || ' ' || conname || ' ' "
                + "|| pg_get_constraintdef(oid) FROM pg_constraint WHERE connamespace = 'public'::regnamespace ORDER BY 1",
                String.class)).isEqualTo(constraintsBefore);
        // 기존 인덱스 7개 그대로 + 새 인덱스 1개만
        assertThat(outboxIndexes()).containsExactlyInAnyOrderElementsOf(
                java.util.stream.Stream.concat(V5_OUTBOX_INDEXES.stream(), java.util.stream.Stream.of(INDEX)).toList());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_indexes WHERE schemaname = 'public'"
                + " AND indexname LIKE 'p66a%'", Integer.class)).isZero();
        // 정의: btree (user_id), 부분 조건 status IN (PENDING, PROCESSING), 유효
        String def = jdbcTemplate.queryForObject("SELECT pg_get_indexdef(?::regclass)", String.class, INDEX);
        assertThat(def).startsWith("CREATE INDEX " + INDEX + " ON public.outbox_events USING btree (user_id) WHERE ")
                .contains("'PENDING'", "'PROCESSING'").doesNotContain("DEAD", "PUBLISHED", "event_type", "UNIQUE");
        assertThat(jdbcTemplate.queryForList("SELECT a.attname FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid "
                + "AND a.attnum = ANY(i.indkey) WHERE i.indexrelid = ?::regclass", String.class, INDEX))
                .containsExactly("user_id");
        assertThat(jdbcTemplate.queryForMap("SELECT indisvalid, indisready, indisunique FROM pg_index "
                + "WHERE indexrelid = ?::regclass", INDEX)).containsEntry("indisvalid", true)
                .containsEntry("indisready", true).containsEntry("indisunique", false);
        // 다시 migrate해도 추가로 적용되는 버전이 없다 (V6까지)
        assertThat(v6.migrate().migrationsExecuted).isZero();
        assertThat(checksums(v6)).isEqualTo(after);

        flyway.migrate();   // 다른 테스트가 쓰는 최신 스키마로 되돌린다 (V7 이후)
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(checksums(flyway)).containsAllEntriesOf(after);
    }

    @Test
    void pendingAnalysisUsesTheV6IndexWithBoundParametersAndGenericPlan() throws Exception {
        assertThat(outboxIndexes()).contains(INDEX);
        long u = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('me@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role)
                SELECT 'other' || g || '@example.com', 'x', 'ROLE_USER' FROM generate_series(1, 50) g""");
        // 다른 사용자 backlog 20,000행 (대부분 PUBLISHED, 일부 PENDING·DEAD)
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    published_at, dead_at)
                SELECT gen_random_uuid(), 'TRANSACTION', g, (SELECT min(id) FROM users WHERE email LIKE 'other%') + g % 50,
                       'ClassificationRequested', '{"trigger":"CSV_IMPORTED"}',
                       CASE WHEN g % 10 = 0 THEN 'PENDING' WHEN g % 10 = 1 THEN 'DEAD' ELSE 'PUBLISHED' END,
                       CASE WHEN g % 10 >= 2 THEN now() END, CASE WHEN g % 10 = 1 THEN now() END
                  FROM generate_series(1, 20000) g""");
        jdbcTemplate.execute("ANALYZE outbox_events");
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            String bound;
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + PENDING_SQL)) {
                ps.setLong(1, u);
                bound = plan(ps.executeQuery());
            }
            assertThat(bound).contains(INDEX).doesNotContain("Seq Scan on outbox_events");
            try (Statement st = c.createStatement()) {
                st.execute("PREPARE v6_pending(bigint) AS " + PENDING_SQL.replace("?", "$1"));
                try {
                    st.execute("SET plan_cache_mode = force_generic_plan");
                    String generic = plan(st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) EXECUTE v6_pending(" + u + ")"));
                    assertThat(generic).contains(INDEX).contains("$1").doesNotContain("Seq Scan on outbox_events");
                } finally {
                    st.execute("RESET plan_cache_mode");
                    st.execute("DEALLOCATE v6_pending");
                }
            }
        }
    }

    private static String plan(ResultSet rs) throws java.sql.SQLException {
        StringBuilder b = new StringBuilder();
        try (rs) {
            while (rs.next()) {
                b.append(rs.getString(1)).append('\n');
            }
        }
        return b.toString();
    }
}
