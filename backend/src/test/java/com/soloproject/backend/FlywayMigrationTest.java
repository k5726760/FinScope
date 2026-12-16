package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.Arrays;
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
 * 모든 마이그레이션을 테스트 전용 DB에 처음부터 적용하고 {@code Flyway.validate()}를 실행한다 (AGENTS §9.4).
 * Gradle Flyway 플러그인(flywayValidate)은 쓰지 않는다.
 */
class FlywayMigrationTest extends PostgresIntegrationTest {

    // 2026-12-10 PX X2: V8 account_tokens 추가
    // 2026-12-11 PX X7: V9 admin_audit_logs 추가
    // 2026-12-11 PX X8: V10 notices 추가
    // 2026-12-13 PX X9: V11 maintenance_windows·service_mode 추가
    // 2026-12-14 PX X11: V12 financial_profiles.work_days·소득 유형 제약 (새 테이블 없음)
    // 2026-12-16 PY Y1: V14 users.nickname·profile_version (새 테이블 없음)
    // 2026-12-16 PY Y2: V15 users.profile_image_key·profile_image_updated_at (새 테이블 없음)
    private static final List<String> SCHEMA_TABLES = List.of("account_tokens", "admin_audit_logs", "alerts", "financial_profiles", "idempotency_keys",
            "import_batches", "maintenance_windows", "monthly_pattern_snapshots", "notices", "outbox_events", "outbox_recoveries",
            "processed_events", "service_mode", "transactions", "users");

    @Autowired
    private Flyway flyway;

    @Test
    void appliesAllMigrationsFromScratchAndValidates() throws Exception {
        // Flyway가 실제로 쓰는 연결도 테스트 전용 DB인지 확인한 뒤에만 clean 한다
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }

        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        flyway.migrate();
        flyway.validate();

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(Arrays.stream(flyway.info().applied()).map(MigrationInfo::getVersion).map(Object::toString))
                .contains("1", "2", "3", "4", "5", "9", "10", "11", "12", "13", "14", "15", "16");   // V2 import_batches.warnings (P3), V3 분석 정밀도 확대 (P5 5-1), V4 스냅샷 확장 (P5 5-6), V5 복구 상태 (P5 5-8)
        assertThat(Arrays.stream(flyway.info().applied()).allMatch(m -> m.getState().isApplied())).isTrue();

        List<String> tables = jdbcTemplate.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history' "
                        + "ORDER BY tablename", String.class);
        assertThat(tables).containsExactlyElementsOf(SCHEMA_TABLES);
    }

    /**
     * V9 admin_audit_logs (PX X7, SCHEMA §12.3): 테이블·컬럼·제약·인덱스가 있고, 기존 V8 체크섬은 그대로다(V1~V8 불변). clean 없이 현재 스키마만 읽는다.
     */
    @Test
    void v9AddsAdminAuditLogsWithoutChangingEarlierMigrations() {
        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || is_nullable FROM information_schema.columns "
                + "WHERE table_name = 'admin_audit_logs' ORDER BY ordinal_position", String.class)).containsExactly(
                "id:bigint:NO", "actor_user_id:bigint:YES", "action:character varying:NO", "target_type:character varying:NO",
                "target_id:bigint:YES", "detail:jsonb:YES", "created_at:timestamp with time zone:NO");
        assertThat(jdbcTemplate.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_admin_audit_logs_created'",
                String.class)).contains("admin_audit_logs", "(created_at DESC, id DESC)");
        assertThat(jdbcTemplate.queryForList("SELECT conname FROM pg_constraint WHERE conrelid = 'admin_audit_logs'::regclass "
                + "ORDER BY conname", String.class)).containsExactly("admin_audit_logs_actor_user_id_fkey", "admin_audit_logs_pkey",
                "ck_admin_audit_logs_action", "ck_admin_audit_logs_target_type");
        assertThat(jdbcTemplate.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conname = 'admin_audit_logs_actor_user_id_fkey'", String.class)).contains("ON DELETE SET NULL");
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);   // V8 체크섬 그대로 (V1~V8 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '9'", Boolean.class)).isTrue();
    }

    /**
     * V10 notices (PX X8, SCHEMA §12.4): 테이블·컬럼·제약·인덱스가 있고, V8·V9 체크섬은 그대로다(V1~V9 불변). V10 파일은 새 테이블·인덱스만 만든다
     * (기존 테이블·데이터를 바꾸는 ALTER·UPDATE·DELETE·DROP·TRUNCATE 없음). clean 없이 현재 스키마와 클래스패스의 파일만 읽는다.
     */
    @Test
    void v10AddsNoticesWithoutChangingEarlierMigrations() throws Exception {
        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || is_nullable || ':' || coalesce(column_default, '-') "
                + "FROM information_schema.columns WHERE table_name = 'notices' ORDER BY ordinal_position", String.class)).containsExactly(
                "id:bigint:NO:-", "title:character varying:NO:-", "body:text:NO:-", "status:character varying:NO:-",
                "pinned:boolean:NO:false", "publish_starts_at:timestamp with time zone:YES:-", "publish_ends_at:timestamp with time zone:YES:-",
                "published_at:timestamp with time zone:YES:-", "sort_at:timestamp with time zone:YES:-", "created_by:bigint:YES:-",
                "updated_by:bigint:YES:-", "created_at:timestamp with time zone:NO:-", "updated_at:timestamp with time zone:NO:-",
                "deleted_at:timestamp with time zone:YES:-", "version:bigint:NO:0");
        assertThat(jdbcTemplate.queryForObject("SELECT is_identity FROM information_schema.columns WHERE table_name = 'notices' "
                + "AND column_name = 'id'", String.class)).isEqualTo("YES");
        assertThat(jdbcTemplate.queryForObject("SELECT character_maximum_length FROM information_schema.columns WHERE table_name = 'notices' "
                + "AND column_name = 'title'", Integer.class)).isEqualTo(100);
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'notices'::regclass ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_notices_body_length CHECK").contains("char_length(body)", "1", "5000"),
                c -> assertThat(c).startsWith("ck_notices_period CHECK").contains("publish_starts_at IS NULL", "publish_ends_at IS NULL",
                        "publish_ends_at > publish_starts_at"),
                c -> assertThat(c).startsWith("ck_notices_published CHECK").contains("published_at IS NOT NULL", "sort_at IS NOT NULL"),
                c -> assertThat(c).startsWith("ck_notices_status CHECK").contains("DRAFT", "PUBLISHED"),
                c -> assertThat(c).startsWith("ck_notices_title_length CHECK").contains("char_length", "title", "1", "100"),
                c -> assertThat(c).isEqualTo("notices_created_by_fkey FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE SET NULL"),
                c -> assertThat(c).startsWith("notices_pkey PRIMARY KEY (id)"),
                c -> assertThat(c).isEqualTo("notices_updated_by_fkey FOREIGN KEY (updated_by) REFERENCES users(id) ON DELETE SET NULL"));
        assertThat(jdbcTemplate.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'notices' ORDER BY indexname", String.class))
                .containsExactly("idx_notices_visible", "notices_pkey");
        assertThat(jdbcTemplate.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_notices_visible'", String.class))
                .contains("(pinned, sort_at DESC, id DESC)", "WHERE", "status", "'PUBLISHED'", "deleted_at IS NULL");
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);   // V9 체크섬 그대로 (V1~V9 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '10'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V10__notices.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(2);   // 문장은 새 테이블·새 인덱스 2개뿐 (ALTER·UPDATE·DELETE·DROP·TRUNCATE·INSERT 문장 없음)
        assertThat(statements.get(0)).startsWith("CREATE TABLE NOTICES (");
        assertThat(statements.get(1)).startsWith("CREATE INDEX IDX_NOTICES_VISIBLE ON NOTICES");
    }

    /**
     * V11 maintenance_windows·service_mode (PX X9, SCHEMA §12.5): 테이블·컬럼·제약·인덱스와 기본 행(id = 1, OFF)이 있고, V8~V10 체크섬은 그대로다
     * (V1~V10 불변). V11 파일은 새 테이블 2개·인덱스 1개와 기본 행 INSERT 하나만 있다(기존 테이블·데이터를 바꾸는 ALTER·UPDATE·DELETE·DROP·TRUNCATE
     * 없음). clean 없이 현재 스키마와 클래스패스의 파일만 읽는다.
     */
    @Test
    void v11AddsMaintenanceTablesWithoutChangingEarlierMigrations() throws Exception {
        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || is_nullable || ':' || coalesce(column_default, '-') "
                + "FROM information_schema.columns WHERE table_name = 'maintenance_windows' ORDER BY ordinal_position", String.class)).containsExactly(
                "id:bigint:NO:-", "title:character varying:NO:-", "body:text:NO:-", "scheduled_start_at:timestamp with time zone:NO:-",
                "scheduled_end_at:timestamp with time zone:NO:-", "status:character varying:NO:-", "created_by:bigint:YES:-",
                "updated_by:bigint:YES:-", "created_at:timestamp with time zone:NO:-", "updated_at:timestamp with time zone:NO:-",
                "version:bigint:NO:0");
        assertThat(jdbcTemplate.queryForObject("SELECT is_identity FROM information_schema.columns WHERE table_name = 'maintenance_windows' "
                + "AND column_name = 'id'", String.class)).isEqualTo("YES");
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'maintenance_windows'::regclass ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_maintenance_windows_body_length CHECK").contains("char_length(body)", "1", "2000"),
                c -> assertThat(c).startsWith("ck_maintenance_windows_period CHECK").contains("scheduled_end_at > scheduled_start_at"),
                c -> assertThat(c).startsWith("ck_maintenance_windows_status CHECK").contains("SCHEDULED", "CANCELLED"),
                c -> assertThat(c).startsWith("ck_maintenance_windows_title_length CHECK").contains("char_length", "title", "1", "100"),
                c -> assertThat(c).isEqualTo("maintenance_windows_created_by_fkey FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE SET NULL"),
                c -> assertThat(c).startsWith("maintenance_windows_pkey PRIMARY KEY (id)"),
                c -> assertThat(c).isEqualTo("maintenance_windows_updated_by_fkey FOREIGN KEY (updated_by) REFERENCES users(id) ON DELETE SET NULL"));
        assertThat(jdbcTemplate.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_maintenance_windows_upcoming'", String.class))
                .contains("(scheduled_end_at, id)", "WHERE", "status", "'SCHEDULED'");

        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || is_nullable || ':' || coalesce(column_default, '-') "
                + "FROM information_schema.columns WHERE table_name = 'service_mode' ORDER BY ordinal_position", String.class)).containsExactly(
                "id:smallint:NO:-", "enabled:boolean:NO:-", "message:character varying:YES:-", "expected_end_at:timestamp with time zone:YES:-",
                "updated_by:bigint:YES:-", "updated_at:timestamp with time zone:NO:-", "version:bigint:NO:0");
        assertThat(jdbcTemplate.queryForObject("SELECT character_maximum_length FROM information_schema.columns WHERE table_name = 'service_mode' "
                + "AND column_name = 'message'", Integer.class)).isEqualTo(500);
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'service_mode'::regclass ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_service_mode_single_row CHECK").contains("id = 1"),
                c -> assertThat(c).startsWith("service_mode_pkey PRIMARY KEY (id)"),
                c -> assertThat(c).isEqualTo("service_mode_updated_by_fkey FOREIGN KEY (updated_by) REFERENCES users(id) ON DELETE SET NULL"));
        // 기본 행: 마이그레이션이 넣고, 공통 초기화(TRUNCATE) 뒤에는 테스트 전용 복원이 되돌린다(E4)
        assertThat(jdbcTemplate.queryForList("SELECT id || ':' || enabled || ':' || coalesce(message, '-') || ':' || coalesce(expected_end_at::text, '-') "
                + "|| ':' || coalesce(updated_by::text, '-') || ':' || version FROM service_mode", String.class)).containsExactly("1:false:-:-:-:0");

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);   // V10 체크섬 그대로 (V1~V10 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '11'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V11__maintenance.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(4);   // 새 테이블 2개·새 인덱스 1개·기본 행 INSERT 1개 (ALTER·UPDATE·DELETE·DROP·TRUNCATE 없음)
        assertThat(statements.get(0)).startsWith("CREATE TABLE MAINTENANCE_WINDOWS (");
        assertThat(statements.get(1)).startsWith("CREATE INDEX IDX_MAINTENANCE_WINDOWS_UPCOMING ON MAINTENANCE_WINDOWS");
        assertThat(statements.get(2)).startsWith("CREATE TABLE SERVICE_MODE (");
        assertThat(statements.get(3)).startsWith("INSERT INTO SERVICE_MODE (ID, ENABLED, UPDATED_AT) VALUES (1, FALSE, NOW())");
    }

    /**
     * V12 소득 유형 1차 (PX X11, SCHEMA §12.6): work_days 컬럼·마스크 제약과 다섯 유형의 조합 제약이 있고, V8~V11 체크섬은 그대로다
     * (V1~V11 불변). V12 파일은 financial_profiles의 컬럼 추가와 제약 교체만 한다(UPDATE·DELETE·INSERT·TRUNCATE·DROP TABLE·인덱스 없음
     * → 기존 행의 값을 바꾸지 않는다). clean 없이 현재 스키마와 클래스패스의 파일만 읽는다.
     * <p>PX X12(2026-12-14, 의도된 변경): V13이 현재 스키마의 {@code ck_fp_pay_cycle}에 IRREGULAR를 더하므로 "V12 당시 IRREGULAR 미허용"은
     * 현재 DB가 아니라 V12 파일 자체(제약 문장 전체 일치·IRREGULAR 없음)와 적용된 V12 체크섬 고정(1732097778, 파일과 적용본이 같음을
     * 보장)으로 확인한다. 현재 스키마의 여섯 유형 제약은 {@link #v13AddsIrregularIncomeWithoutTouchingRows}가 확인한다.
     */
    @Test
    void v12AddsWorkDaysAndIncomeTypeConstraintsWithoutTouchingRows() throws Exception {
        assertThat(jdbcTemplate.queryForObject("SELECT data_type || ':' || is_nullable || ':' || coalesce(column_default, '-') "
                + "FROM information_schema.columns WHERE table_name = 'financial_profiles' AND column_name = 'work_days'", String.class))
                .isEqualTo("smallint:YES:-");
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'financial_profiles'::regclass AND conname IN ('ck_fp_work_days', 'ck_fp_pay_cycle', "
                + "'ck_fp_pay_cycle_fields') ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_fp_pay_cycle CHECK").contains("MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE"),
                c -> assertThat(c).startsWith("ck_fp_pay_cycle_fields CHECK").contains("work_days IS NULL", "work_days IS NOT NULL",
                        "pay_amount = 0"),
                c -> assertThat(c).startsWith("ck_fp_work_days CHECK").contains("work_days >= 1", "work_days <= 127"));

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '11'", Integer.class))
                .isEqualTo(871991750);   // V11 체크섬 그대로 (V1~V11 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '12'", Boolean.class)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '12'", Integer.class))
                .isEqualTo(1732097778);   // 적용된 V12 = 아래에서 읽는 V12 파일 (X12)
        assertThat(flyway.info().pending()).isEmpty();

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V12__income_types.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(6).allSatisfy(st -> assertThat(st).startsWith("ALTER TABLE FINANCIAL_PROFILES"))
                .noneSatisfy(st -> assertThat(st).containsAnyOf("UPDATE ", "DELETE", "INSERT", "TRUNCATE", "DROP TABLE",
                        "DROP COLUMN", "INDEX", "SET DEFAULT"));
        assertThat(statements.get(0)).isEqualTo("ALTER TABLE FINANCIAL_PROFILES ADD COLUMN WORK_DAYS SMALLINT NULL");
        assertThat(statements.stream().filter(st -> st.contains("DROP CONSTRAINT")))
                .containsExactly("ALTER TABLE FINANCIAL_PROFILES DROP CONSTRAINT CK_FP_PAY_CYCLE",
                        "ALTER TABLE FINANCIAL_PROFILES DROP CONSTRAINT CK_FP_PAY_CYCLE_FIELDS");
        // V12 시점 계약: 다섯 유형만 허용하고 IRREGULAR는 없었다 (X12 전 doesNotContain("IRREGULAR")와 같은 의도, 파일 기준)
        assertThat(statements).contains("ALTER TABLE FINANCIAL_PROFILES\n    ADD CONSTRAINT CK_FP_PAY_CYCLE CHECK (PAY_CYCLE IN "
                + "('MONTHLY', 'BIWEEKLY', 'WEEKLY', 'DAILY', 'NONE'))").noneSatisfy(st -> assertThat(st).contains("IRREGULAR"));
    }

    /**
     * V13 소득 유형 2차 (PX X12, SCHEMA §12.7): expected_monthly_income 컬럼·범위 제약, 여섯 유형의 조합 제약, IRREGULAR만 예상 소득을
     * 가질 수 있는 제약이 있고, V8~V12 체크섬은 그대로다(V1~V12 불변). V13 파일은 financial_profiles의 컬럼 추가와 제약 교체·추가만
     * 한다(UPDATE·DELETE·INSERT·TRUNCATE·DROP TABLE·인덱스·기본값 없음 → 기존 행의 값을 바꾸지 않는다). clean 없이 현재 스키마와
     * 클래스패스의 파일만 읽는다.
     */
    @Test
    void v13AddsIrregularIncomeWithoutTouchingRows() throws Exception {
        assertThat(jdbcTemplate.queryForObject("SELECT data_type || ':' || is_nullable || ':' || coalesce(column_default, '-') "
                + "FROM information_schema.columns WHERE table_name = 'financial_profiles' AND column_name = 'expected_monthly_income'",
                String.class)).isEqualTo("bigint:YES:-");
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'financial_profiles'::regclass AND conname IN ('ck_fp_expected_monthly_income', "
                + "'ck_fp_expected_only_irregular', 'ck_fp_pay_cycle', 'ck_fp_pay_cycle_fields', 'ck_fp_work_days') ORDER BY conname",
                String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_fp_expected_monthly_income CHECK")
                        .contains("expected_monthly_income >= 0", "expected_monthly_income <=", "999999999999"),
                c -> assertThat(c).startsWith("ck_fp_expected_only_irregular CHECK")
                        .contains("'IRREGULAR'", "expected_monthly_income IS NULL"),
                c -> assertThat(c).startsWith("ck_fp_pay_cycle CHECK")
                        .contains("MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE", "IRREGULAR"),
                c -> assertThat(c).startsWith("ck_fp_pay_cycle_fields CHECK").contains("'IRREGULAR'", "work_days IS NULL",
                        "work_days IS NOT NULL", "pay_amount = 0"),
                c -> assertThat(c).startsWith("ck_fp_work_days CHECK").contains("work_days >= 1", "work_days <= 127"));

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '11'", Integer.class))
                .isEqualTo(871991750);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '12'", Integer.class))
                .isEqualTo(1732097778);   // V12 체크섬 그대로 (V1~V12 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '13'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();
        // PY Y1(2026-12-16, 의도된 변경): V14가 생겨 최신 버전은 14다. V13 적용 여부는 위 success로 확인하고, 최신 버전 단언은 V14 테스트에도 있다
        // PY Y2(2026-12-16, 의도된 변경): V15가 생겨 최신 버전은 15다(V15 테스트에도 같은 단언)
        // PY Y3(2026-12-16, 의도된 변경): V16이 생겨 최신 버전은 16이다(V16 테스트에도 같은 단언)
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("16");

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V13__irregular_income.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(7).allSatisfy(st -> assertThat(st).startsWith("ALTER TABLE FINANCIAL_PROFILES"))
                .noneSatisfy(st -> assertThat(st).containsAnyOf("UPDATE ", "DELETE", "INSERT", "TRUNCATE", "DROP TABLE",
                        "DROP COLUMN", "INDEX", "DEFAULT"));
        assertThat(statements.get(0)).isEqualTo("ALTER TABLE FINANCIAL_PROFILES ADD COLUMN EXPECTED_MONTHLY_INCOME BIGINT NULL");
        assertThat(statements.stream().filter(st -> st.contains("DROP CONSTRAINT")))
                .containsExactly("ALTER TABLE FINANCIAL_PROFILES DROP CONSTRAINT CK_FP_PAY_CYCLE",
                        "ALTER TABLE FINANCIAL_PROFILES DROP CONSTRAINT CK_FP_PAY_CYCLE_FIELDS");
    }

    /**
     * V14 닉네임·프로필 버전 (PY Y1, SCHEMA §13.1): users에 nickname(VARCHAR(12) NULL)·profile_version(BIGINT NOT NULL DEFAULT 0) 컬럼과
     * 두 CHECK가 있고 닉네임 인덱스는 없다(중복 허용). V8~V13 체크섬은 그대로다(V1~V13 불변). V14 파일은 users의 컬럼 추가와 제약 추가만 한다
     * (UPDATE·DELETE·INSERT·TRUNCATE·DROP·인덱스 없음, 기본값은 상수 0 → 기존 행의 다른 값을 바꾸지 않고 nickname NULL·profile_version 0).
     * clean 없이 현재 스키마와 클래스패스의 파일만 읽는다(새 파괴적 경로 없음). 실제 V13 → V14 업그레이드 위의 기존 행은 이 테스트가 만들지 않는다.
     */
    @Test
    void v14AddsNicknameAndProfileVersionWithoutTouchingRows() throws Exception {
        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || coalesce(character_maximum_length::text, '-') "
                + "|| ':' || is_nullable || ':' || coalesce(column_default, '-') FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'users' AND column_name IN ('nickname', 'profile_version') "
                + "ORDER BY column_name", String.class))
                .containsExactly("nickname:character varying:12:YES:-", "profile_version:bigint:-:NO:0");
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'users'::regclass AND conname IN ('ck_users_nickname_format', 'ck_users_profile_version') "
                + "ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_users_nickname_format CHECK").contains("nickname IS NULL", "char_length(", "2", "12",
                        "[[:space:]]"),
                c -> assertThat(c).isEqualTo("ck_users_profile_version CHECK ((profile_version >= 0))"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename = 'users' AND indexdef ILIKE '%nickname%'",
                Integer.class)).isZero();   // 중복 허용: 닉네임 인덱스 없음

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '11'", Integer.class))
                .isEqualTo(871991750);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '12'", Integer.class))
                .isEqualTo(1732097778);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '13'", Integer.class))
                .isEqualTo(-1070917741);   // V13 체크섬 그대로 (V1~V13 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '14'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();
        // PY Y2(2026-12-16, 의도된 변경): V15가 생겨 최신 버전은 15다. V14 적용 여부는 위 success로 확인한다
        // PY Y3(2026-12-16, 의도된 변경): V16이 생겨 최신 버전은 16이다
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("16");

        // 새 컬럼을 넣지 않은 행(V14 전 행과 같은 모양)은 nickname NULL·profile_version 0이고 다른 값은 넣은 그대로다
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role, ledger_version, analysis_version, token_version) "
                + "VALUES ('v14-legacy@example.com', '$2a$10$legacyhashA', 'ROLE_ADMIN', 5, 2, 3)");
        assertThat(jdbcTemplate.queryForObject("SELECT concat_ws('|', email, password_hash, role, ledger_version, analysis_version, "
                + "token_version, coalesce(nickname, 'NULL'), profile_version) FROM users WHERE email = 'v14-legacy@example.com'", String.class))
                .isEqualTo("v14-legacy@example.com|$2a$10$legacyhashA|ROLE_ADMIN|5|2|3|NULL|0");

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V14__users_nickname.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(4).allSatisfy(st -> assertThat(st).startsWith("ALTER TABLE USERS"))
                .noneSatisfy(st -> assertThat(st).containsAnyOf("UPDATE ", "DELETE", "INSERT", "TRUNCATE", "DROP", "INDEX", "SET DEFAULT"));
        assertThat(statements).containsExactly(
                "ALTER TABLE USERS ADD COLUMN NICKNAME VARCHAR(12) NULL",
                "ALTER TABLE USERS ADD COLUMN PROFILE_VERSION BIGINT NOT NULL DEFAULT 0",
                "ALTER TABLE USERS\n    ADD CONSTRAINT CK_USERS_NICKNAME_FORMAT\n        CHECK (NICKNAME IS NULL OR (CHAR_LENGTH(NICKNAME) BETWEEN 2 "
                        + "AND 12 AND NICKNAME !~ '[[:SPACE:]]'))",
                "ALTER TABLE USERS ADD CONSTRAINT CK_USERS_PROFILE_VERSION CHECK (PROFILE_VERSION >= 0)");
    }

    /**
     * V15 프로필 사진 (PY Y2, SCHEMA §13.2): users에 profile_image_key(VARCHAR(40) NULL)·profile_image_updated_at(TIMESTAMPTZ NULL) 컬럼과
     * 두 CHECK(키 형식·짝)가 있고 사진 인덱스는 없다. V8~V14 체크섬은 그대로다(V1~V14 불변). V15 파일은 users의 컬럼 추가와 제약 추가만 한다
     * (UPDATE·DELETE·INSERT·TRUNCATE·DROP·인덱스·DEFAULT 없음 → 기존 행의 다른 값을 바꾸지 않고 두 컬럼 NULL). clean 없이 현재 스키마와
     * 클래스패스의 파일만 읽는다(새 파괴적 경로 없음). 실제 V14 → V15 업그레이드 위의 기존 행은 이 테스트가 만들지 않는다.
     */
    @Test
    void v15AddsProfileImageColumnsWithoutTouchingRows() throws Exception {
        assertThat(jdbcTemplate.queryForList("SELECT column_name || ':' || data_type || ':' || coalesce(character_maximum_length::text, '-') "
                + "|| ':' || is_nullable || ':' || coalesce(column_default, '-') FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = 'users' AND column_name IN ('profile_image_key', 'profile_image_updated_at') "
                + "ORDER BY column_name", String.class))
                .containsExactly("profile_image_key:character varying:40:YES:-", "profile_image_updated_at:timestamp with time zone:-:YES:-");
        assertThat(jdbcTemplate.queryForList("SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conrelid = 'users'::regclass AND conname IN ('ck_users_profile_image_key', 'ck_users_profile_image_pair') "
                + "ORDER BY conname", String.class)).satisfiesExactly(
                c -> assertThat(c).startsWith("ck_users_profile_image_key CHECK").contains("profile_image_key IS NULL",
                        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", ".jpg$"),
                c -> assertThat(c).startsWith("ck_users_profile_image_pair CHECK").contains("num_nonnulls(profile_image_key, profile_image_updated_at)",
                        "0", "2"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename = 'users' AND indexdef ILIKE '%profile_image%'",
                Integer.class)).isZero();

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '11'", Integer.class))
                .isEqualTo(871991750);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '12'", Integer.class))
                .isEqualTo(1732097778);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '13'", Integer.class))
                .isEqualTo(-1070917741);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '14'", Integer.class))
                .isEqualTo(1933445726);   // V14 체크섬 그대로 (V1~V14 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '15'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();
        // PY Y3(2026-12-16, 의도된 변경): V16이 생겨 최신 버전은 16이다. V15 적용 여부는 위 success로 확인한다
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("16");

        // 새 컬럼을 넣지 않은 행(V15 전 행과 같은 모양)은 두 사진 컬럼이 NULL이고 다른 값은 넣은 그대로다
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role, ledger_version, analysis_version, token_version, nickname, "
                + "profile_version) VALUES ('v15-legacy@example.com', '$2a$10$legacyhashB', 'ROLE_ADMIN', 5, 2, 3, '핀플래너', 4)");
        assertThat(jdbcTemplate.queryForObject("SELECT concat_ws('|', email, password_hash, role, ledger_version, analysis_version, "
                + "token_version, nickname, profile_version, coalesce(profile_image_key, 'NULL'), "
                + "coalesce(profile_image_updated_at::text, 'NULL')) FROM users WHERE email = 'v15-legacy@example.com'", String.class))
                .isEqualTo("v15-legacy@example.com|$2a$10$legacyhashB|ROLE_ADMIN|5|2|3|핀플래너|4|NULL|NULL");

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V15__users_profile_image.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(4).allSatisfy(st -> assertThat(st).startsWith("ALTER TABLE USERS"))
                .noneSatisfy(st -> assertThat(st).containsAnyOf("UPDATE ", "DELETE", "INSERT", "TRUNCATE", "DROP", "INDEX", "DEFAULT"));
        assertThat(statements.subList(0, 2)).containsExactly(
                "ALTER TABLE USERS ADD COLUMN PROFILE_IMAGE_KEY VARCHAR(40) NULL",
                "ALTER TABLE USERS ADD COLUMN PROFILE_IMAGE_UPDATED_AT TIMESTAMPTZ NULL");
        assertThat(statements.get(2)).contains("ADD CONSTRAINT CK_USERS_PROFILE_IMAGE_KEY", "PROFILE_IMAGE_KEY IS NULL");
        assertThat(statements.get(3)).contains("ADD CONSTRAINT CK_USERS_PROFILE_IMAGE_PAIR",
                "NUM_NONNULLS(PROFILE_IMAGE_KEY, PROFILE_IMAGE_UPDATED_AT) IN (0, 2)");
    }

    /**
     * V16 회원 탈퇴 감사 동작 (PY Y3, SCHEMA §13.3): {@code ck_admin_audit_logs_action}이 기존 14개 값과 {@code ACCOUNT_WITHDRAWAL}을 허용한다.
     * 같은 이름으로 다시 만들고 다른 제약·FK 삭제 정책은 바꾸지 않는다. V8~V15 체크섬은 그대로다(V1~V15 불변). V16 파일은 이 CHECK 하나의
     * DROP·ADD만 한다(UPDATE·DELETE·INSERT·TRUNCATE·테이블 DROP 없음 → 기존 감사 행 불변). clean 없이 현재 스키마와 클래스패스 파일만 읽는다.
     */
    /** 대문자로 바꾼 SQL 문장에서 문자열 리터럴('...', '' 이스케이프 포함)을 지운 뒤 남은 금지 명령을 찾는다 */
    private static List<String> forbiddenSqlCommands(String upperStatement) {
        String outsideLiterals = upperStatement.replaceAll("'(?:[^']|'')*'", "''");
        return List.of("UPDATE", "DELETE", "INSERT", "TRUNCATE", "DROP TABLE", "DROP COLUMN").stream()
                .filter(cmd -> java.util.regex.Pattern.compile("\\b" + cmd.replace(" ", "\\s+") + "\\b").matcher(outsideLiterals).find())
                .toList();
    }

    @Test
    void v16AllowsAccountWithdrawalAuditActionOnly() throws Exception {
        String def = jdbcTemplate.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'admin_audit_logs'::regclass "
                + "AND conname = 'ck_admin_audit_logs_action'", String.class);
        for (String action : List.of("BOOTSTRAP_PROMOTE", "ROLE_GRANT", "ROLE_REVOKE", "NOTICE_CREATE", "NOTICE_UPDATE", "NOTICE_DELETE",
                "NOTICE_PUBLISH", "NOTICE_UNPUBLISH", "MAINTENANCE_WINDOW_CREATE", "MAINTENANCE_WINDOW_UPDATE", "MAINTENANCE_WINDOW_CANCEL",
                "SERVICE_MODE_ON", "SERVICE_MODE_OFF", "SERVICE_MODE_EMERGENCY_OFF", "ACCOUNT_WITHDRAWAL")) {
            assertThat(def).contains("'" + action + "'");
        }
        assertThat(def.split("'", -1).length).isEqualTo(15 * 2 + 1);                  // 정확히 15개 값
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_constraint WHERE conrelid = 'admin_audit_logs'::regclass "
                + "AND conname = 'ck_admin_audit_logs_action'", Integer.class)).isOne();

        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '8'", Integer.class))
                .isEqualTo(-1580981439);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '9'", Integer.class))
                .isEqualTo(-2098650743);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '10'", Integer.class))
                .isEqualTo(1807263998);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '11'", Integer.class))
                .isEqualTo(871991750);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '12'", Integer.class))
                .isEqualTo(1732097778);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '13'", Integer.class))
                .isEqualTo(-1070917741);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '14'", Integer.class))
                .isEqualTo(1933445726);
        assertThat(jdbcTemplate.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '15'", Integer.class))
                .isEqualTo(-760844741);   // V15 체크섬 그대로 (V1~V15 불변)
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '16'", Boolean.class)).isTrue();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("16");

        String sql;
        try (java.io.InputStream in = getClass().getResourceAsStream("/db/migration/V16__admin_audit_logs_account_withdrawal.sql")) {
            assertThat(in).isNotNull();
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String code = sql.lines().map(l -> l.replaceAll("--.*$", "")).collect(java.util.stream.Collectors.joining("\n"))
                .toUpperCase(java.util.Locale.ROOT);
        List<String> statements = Arrays.stream(code.split(";")).map(String::strip).filter(st -> !st.isEmpty()).toList();
        assertThat(statements).hasSize(2).allSatisfy(st -> assertThat(st).startsWith("ALTER TABLE ADMIN_AUDIT_LOGS"));
        // 금지 명령 검사는 SQL 문자열 리터럴('NOTICE_DELETE' 같은 감사 action 값)을 빼고 명령 부분만 본다. 리터럴 밖의 명령은 그대로 잡힌다
        assertThat(statements).allSatisfy(st -> assertThat(forbiddenSqlCommands(st)).as(st).isEmpty());
        // 대조 사례: 허용 문자열은 통과하고 실제 파괴적 명령(리터럴 밖)은 검출된다
        assertThat(forbiddenSqlCommands("CHECK (ACTION IN ('NOTICE_DELETE', 'ROLE_UPDATE'))")).isEmpty();
        assertThat(forbiddenSqlCommands("DELETE FROM ADMIN_AUDIT_LOGS WHERE ACTION = 'NOTICE_DELETE'")).containsExactly("DELETE");
        assertThat(forbiddenSqlCommands("UPDATE USERS SET ROLE = 'X'")).containsExactly("UPDATE");
        assertThat(forbiddenSqlCommands("INSERT INTO T VALUES ('it''s DELETE')")).containsExactly("INSERT");
        assertThat(forbiddenSqlCommands("TRUNCATE ADMIN_AUDIT_LOGS")).containsExactly("TRUNCATE");
        assertThat(forbiddenSqlCommands("DROP TABLE ADMIN_AUDIT_LOGS")).containsExactly("DROP TABLE");
        assertThat(statements.get(0)).isEqualTo("ALTER TABLE ADMIN_AUDIT_LOGS DROP CONSTRAINT CK_ADMIN_AUDIT_LOGS_ACTION");
        assertThat(statements.get(1)).contains("ADD CONSTRAINT CK_ADMIN_AUDIT_LOGS_ACTION", "'ACCOUNT_WITHDRAWAL'");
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
        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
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

    /**
     * V1·V2가 적용된 DB에 기존 분석 값이 있는 상태에서 V3를 적용한다 (P5 5-1, additive).
     * 정수부만 넓어지고(scale 유지) 기존 값·NULL·제약·인덱스·V1/V2 체크섬이 그대로인지 확인한다.
     * 마지막에 최신 버전까지 적용된 상태로 끝나 다른 테스트가 쓰는 스키마와 같다.
     */
    @Test
    void v3UpgradeWidensPrecisionAndKeepsExistingValues() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v2 = Flyway.configure().configuration(flyway.getConfiguration()).target("2").load();
        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        v2.migrate();
        assertThat(numericType("transactions", "anomaly_score")).isEqualTo("8,3");
        assertThat(numericType("monthly_pattern_snapshots", "variable_daily_average")).isEqualTo("15,2");
        Map<String, Integer> checksumsBefore = appliedChecksums(v2);
        List<String> constraintsBefore = constraints();
        List<String> indexesBefore = indexes();

        long userId = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('v2@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        long scored = insertExpense(userId, "a", new BigDecimal("12.345"));
        long maxOld = insertExpense(userId, "b", new BigDecimal("-99999.999"));
        long unscored = insertExpense(userId, "c", null);
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, basis_months,
                    observed_days, analytics_version)
                VALUES (?, DATE '2019-10-01', DATE '2019-10-01', 1, 1, 1, 1969874, ?, 2839248, 3, 92, 'rules-v4.1')
                """, userId, new BigDecimal("9999999999999.99"));   // 기존 NUMERIC(15,2) 최댓값

        // V4(P5 5-6)가 생긴 뒤로는 V3까지만 올려 V3의 변화만 비교한다 (최신까지 올리면 V4 제약이 더해진다)
        Flyway v3 = Flyway.configure().configuration(flyway.getConfiguration()).target("3").load();
        v3.migrate();
        v3.validate();

        assertThat(v3.info().pending()).isEmpty();
        assertThat(numericType("transactions", "anomaly_score")).isEqualTo("18,3");
        assertThat(numericType("monthly_pattern_snapshots", "variable_daily_average")).isEqualTo("17,2");
        assertThat(nullable("transactions", "anomaly_score")).isTrue();
        assertThat(nullable("monthly_pattern_snapshots", "variable_daily_average")).isFalse();

        assertThat(score(scored)).isEqualTo("12.345");
        assertThat(score(maxOld)).isEqualTo("-99999.999");
        assertThat(score(unscored)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT variable_daily_average::text FROM monthly_pattern_snapshots",
                String.class)).isEqualTo("9999999999999.99");

        Map<String, Integer> checksumsAfter = appliedChecksums(v3);
        assertThat(checksumsAfter).containsAllEntriesOf(checksumsBefore).containsKey("3");
        assertThat(constraints()).containsExactlyElementsOf(constraintsBefore);
        assertThat(indexes()).containsExactlyElementsOf(indexesBefore);
        flyway.migrate();   // 다른 테스트가 쓰는 최신 스키마로 되돌린다
        flyway.validate();
    }

    /**
     * V1~V3가 적용된 DB에 기존 스냅샷이 있는 상태에서 V4를 적용한다 (P5 5-6 F7, additive).
     * 새 두 컬럼은 NULL 허용이고 기존 행은 NULL로 남으며(0·계산값을 채우지 않음), 기존 값·제약·인덱스·V1~V3 체크섬은 그대로다.
     */
    @Test
    void v4UpgradeAddsForecastColumnsAsNullForExistingSnapshots() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v3 = Flyway.configure().configuration(flyway.getConfiguration()).target("3").load();
        GuardedDatabaseReset.clean(flyway);   // 2026-12-08: 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        v3.migrate();
        Map<String, Integer> checksumsBefore = appliedChecksums(v3);
        List<String> constraintsBefore = constraints();
        List<String> indexesBefore = indexes();
        long userId = jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES ('v3@example.com', 'x', 'ROLE_USER') RETURNING id",
                Long.class);
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule,
                    anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at)
                VALUES (?, DATE '2019-10-01', DATE '2019-10-01', 4, 5, 6, 1969874, 28044.30, 2839248,
                    '[{"name":"Spotify","amount":14378,"billing_day":9}]', 431154, 3, 92, TRUE, 'rules-v4.1',
                    TIMESTAMPTZ '2019-10-01 09:00:00+09')""", userId);
        String before = jdbcTemplate.queryForObject("SELECT row(s.*)::text FROM monthly_pattern_snapshots s", String.class);

        // V5(P5 5-8)가 생긴 뒤로는 V4까지만 올려 V4의 변화만 비교한다 (최신까지 올리면 V5 제약·인덱스가 더해진다)
        Flyway v4 = Flyway.configure().configuration(flyway.getConfiguration()).target("4").load();
        v4.migrate();
        v4.validate();

        assertThat(v4.info().pending()).isEmpty();
        assertThat(numericType("monthly_pattern_snapshots", "coverage_ratio")).isEqualTo("5,2");
        assertThat(nullable("monthly_pattern_snapshots", "long_term_monthly_expense")).isTrue();
        assertThat(nullable("monthly_pattern_snapshots", "coverage_ratio")).isTrue();
        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM monthly_pattern_snapshots");
        assertThat(row.get("long_term_monthly_expense")).isNull();
        assertThat(row.get("coverage_ratio")).isNull();
        assertThat(jdbcTemplate.queryForObject("""
                SELECT row(s.user_id, s.target_month, s.as_of_date, s.ledger_version, s.analysis_version, s.profile_version,
                       s.fixed_monthly_total, s.variable_daily_average, s.predicted_monthly_expense, s.fixed_schedule,
                       s.anomaly_total, s.basis_months, s.observed_days, s.low_confidence, s.analytics_version,
                       s.generated_at, s.id)::text FROM monthly_pattern_snapshots s""", String.class))
                .isEqualTo(reorder(before));   // 기존 컬럼 값 그대로

        Map<String, Integer> checksumsAfter = appliedChecksums(v4);
        assertThat(checksumsAfter).containsAllEntriesOf(checksumsBefore).containsKey("4");
        List<String> added = new java.util.ArrayList<>(constraints());
        assertThat(added).containsAll(constraintsBefore);
        added.removeAll(constraintsBefore);
        assertThat(added).hasSize(3).allMatch(c -> c.startsWith("monthly_pattern_snapshots ck_snapshot_"));
        assertThat(indexes()).containsExactlyElementsOf(indexesBefore);
        flyway.migrate();   // 다른 테스트가 쓰는 최신 스키마로 되돌린다
    }

    /** row(s.*) 순서(id가 맨 앞)를 위 비교 순서(id가 맨 뒤)로 바꾼다 */
    private static String reorder(String rowText) {
        String inner = rowText.substring(1, rowText.length() - 1);
        int comma = inner.indexOf(',');
        return "(" + inner.substring(comma + 1) + "," + inner.substring(0, comma) + ")";
    }

    private long insertExpense(long userId, String key, BigDecimal score) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, anomaly_score, row_fingerprint)
                VALUES (?, 'CSV', DATE '2019-09-22', 'Shop', 'shop', 1000, 'EXPENSE', 'Shopping', 'VARIABLE', ?, ?)
                RETURNING id
                """, Long.class, userId, score, key.repeat(64));
    }

    private String score(long id) {
        return jdbcTemplate.queryForObject("SELECT anomaly_score::text FROM transactions WHERE id = ?", String.class, id);
    }

    private String numericType(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT numeric_precision || ',' || numeric_scale FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private boolean nullable(String table, String column) {
        return "YES".equals(jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column));
    }

    /** 두 테이블의 제약 이름·정의 (CHECK·FK·UNIQUE·PK·NOT NULL 외 테이블 제약) */
    private List<String> constraints() {
        return jdbcTemplate.queryForList("""
                SELECT conrelid::regclass || ' ' || conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conrelid IN ('transactions'::regclass, 'monthly_pattern_snapshots'::regclass)
                 ORDER BY 1
                """, String.class);
    }

    private List<String> indexes() {
        return jdbcTemplate.queryForList("""
                SELECT indexname || ' ' || indexdef FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename IN ('transactions', 'monthly_pattern_snapshots')
                 ORDER BY 1
                """, String.class);
    }

    private static Map<String, Integer> appliedChecksums(Flyway f) {
        Map<String, Integer> m = new TreeMap<>();
        for (MigrationInfo info : f.info().applied()) {
            m.put(info.getVersion().toString(), info.getChecksum());
        }
        return m;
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
