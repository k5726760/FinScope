package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.Arrays;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 모든 마이그레이션을 테스트 전용 DB에 처음부터 적용하고 {@code Flyway.validate()}를 실행한다 (AGENTS §9.4).
 * Gradle Flyway 플러그인(flywayValidate)은 쓰지 않는다.
 */
class FlywayMigrationTest extends PostgresIntegrationTest {

    private static final List<String> SCHEMA_TABLES = List.of("alerts", "financial_profiles", "idempotency_keys",
            "import_batches", "monthly_pattern_snapshots", "outbox_events", "processed_events", "transactions", "users");

    @Autowired
    private Flyway flyway;

    @Test
    void appliesAllMigrationsFromScratchAndValidates() throws Exception {
        // Flyway가 실제로 쓰는 연결도 테스트 전용 DB인지 확인한 뒤에만 clean 한다
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }

        flyway.clean();
        flyway.migrate();
        flyway.validate();

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(Arrays.stream(flyway.info().applied()).map(MigrationInfo::getVersion).map(Object::toString))
                .contains("1", "2");   // V2 import_batches.warnings (P3, V1은 수정하지 않음)
        assertThat(Arrays.stream(flyway.info().applied()).allMatch(m -> m.getState().isApplied())).isTrue();

        List<String> tables = jdbcTemplate.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history' "
                        + "ORDER BY tablename", String.class);
        assertThat(tables).containsExactlyElementsOf(SCHEMA_TABLES);
    }

    /**
     * V1만 적용된 DB에 기존 import 행이 있는 상태에서 V2를 적용해도 행이 그대로 남고 warnings는 NULL이다 (additive, P3).
     * 마지막에 최신 버전까지 다시 적용해 다른 테스트가 쓰는 스키마로 되돌린다.
     */
    @Test
    void v2UpgradeKeepsExistingV1Rows() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v1 = Flyway.configure().configuration(flyway.getConfiguration()).target("1").load();
        flyway.clean();
        v1.migrate();
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role) VALUES ('v1@example.com', 'x', 'ROLE_USER')");
        jdbcTemplate.update("INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, "
                + "status, period_start, period_end) SELECT id, 'KAGGLE_SAMPLE', 'old.csv', repeat('a', 64), 'old.csv', "
                + "'COMPLETED', DATE '2018-01-01', DATE '2019-09-30' FROM users");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_name = 'import_batches' AND column_name = 'warnings'", Long.class)).isZero();

        flyway.migrate();
        flyway.validate();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches WHERE original_filename = 'old.csv' "
                + "AND warnings IS NULL AND status = 'COMPLETED'", Long.class)).isEqualTo(1);
    }

    @Test
    void partialUniqueIndexesExistAsIndexes() {
        List<String> indexes = jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'", String.class);
        assertThat(indexes).contains("uq_users_email_lower", "uq_import_in_progress", "uq_import_completed_file",
                "uq_tx_refund_of", "uq_alert_anomaly_tx", "uq_alert_budget_daily", "idx_tx_user_date",
                "idx_tx_user_expense_active", "idx_outbox_user_processing", "idx_alerts_unread");
    }
}
