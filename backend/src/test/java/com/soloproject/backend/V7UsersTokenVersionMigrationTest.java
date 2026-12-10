package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * V7 users 인증 상태 (PX X1, SCHEMA §12.1). 테스트 전용 DB에서만: V6까지 적용한 스키마에 합성 기존 사용자 행을 넣고 V7을 적용해
 * <ul>
 *   <li>기존 행·기존 컬럼 값 그대로, token_version = 0, email_verified_at = NULL (일괄 인증 없음, R14)</li>
 *   <li>새 컬럼 정의(BIGINT NOT NULL DEFAULT 0, TIMESTAMPTZ NULL)와 CHECK 1개만 추가, 다른 제약 그대로</li>
 *   <li>token_version 음수·NULL 거부(INSERT·UPDATE, AGENTS §8 NULL CHECK 규칙)</li>
 *   <li>V1~V6 체크섬 불변, validate, 다시 migrate해도 추가 적용 없음</li>
 * </ul>
 * clean은 {@link GuardedDatabaseReset#clean}(같은 DataSource 연결로 파괴적 작업 검사 후에만)으로만 한다. 마지막 상태는 최신 스키마라
 * 다른 테스트에 영향이 없다. 빈 스키마 V1~V7 경로는 {@code FlywayMigrationTest}가 검증한다.
 */
class V7UsersTokenVersionMigrationTest extends PostgresIntegrationTest {

    private static final String CONSTRAINTS_SQL = "SELECT conrelid::regclass || ' ' || conname || ' ' "
            + "|| pg_get_constraintdef(oid) FROM pg_constraint WHERE connamespace = 'public'::regnamespace ORDER BY 1";
    private static final String OLD_COLUMNS_ROW_SQL = "SELECT row(u.id, u.email, u.password_hash, u.role, u.ledger_version, "
            + "u.analysis_version, u.created_at)::text FROM users u ORDER BY u.id";

    @Autowired
    private Flyway flyway;

    private static Map<String, Integer> checksums(Flyway f) {
        Map<String, Integer> m = new TreeMap<>();
        for (MigrationInfo info : f.info().applied()) {
            m.put(info.getVersion().toString(), info.getChecksum());
        }
        return m;
    }

    private List<String> usersColumns() {
        return jdbcTemplate.queryForList("SELECT column_name || ' ' || data_type || ' ' || is_nullable || ' ' "
                + "|| coalesce(column_default, '-') FROM information_schema.columns WHERE table_schema = 'public' "
                + "AND table_name = 'users' ORDER BY ordinal_position", String.class);
    }

    @Test
    void v7UpgradeKeepsExistingUsersAndAddsOnlyTheTwoColumnsAndTheCheck() throws Exception {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        Flyway v6 = Flyway.configure().configuration(flyway.getConfiguration()).target("6").load();
        GuardedDatabaseReset.clean(flyway);   // 같은 DataSource 연결로 파괴적 작업 검사 후에만 clean
        v6.migrate();
        Map<String, Integer> before = checksums(v6);
        assertThat(before).containsOnlyKeys("1", "2", "3", "4", "5", "6");
        List<String> columnsBefore = usersColumns();
        assertThat(columnsBefore).noneMatch(c -> c.startsWith("token_version") || c.startsWith("email_verified_at"));

        // 합성 기존 사용자: 일반·관리자, 분석 버전이 0이 아닌 행
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role, ledger_version, analysis_version)
                VALUES ('legacy-user@example.com', '$2a$10$legacyhashA', 'ROLE_USER', 5, 2),
                       ('legacy-admin@example.com', '$2a$10$legacyhashB', 'ROLE_ADMIN', 0, 0)""");
        List<String> rowsBefore = jdbcTemplate.queryForList(OLD_COLUMNS_ROW_SQL, String.class);
        List<String> constraintsBefore = jdbcTemplate.queryForList(CONSTRAINTS_SQL, String.class);
        assertThat(rowsBefore).hasSize(2);

        // 2026-12-10 PX X2: V8 이후에도 V6 → V7 업그레이드만 정확히 확인하도록 target("7")까지 적용한다. 마지막에 최신 버전으로 되돌린다.
        Flyway v7 = Flyway.configure().configuration(flyway.getConfiguration()).target("7").load();
        v7.migrate();
        v7.validate();

        assertThat(v7.info().pending()).isEmpty();
        Map<String, Integer> after = checksums(v7);
        assertThat(after).containsAllEntriesOf(before).containsOnlyKeys("1", "2", "3", "4", "5", "6", "7");   // V1~V6 체크섬 불변
        assertThat(jdbcTemplate.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '7'",
                Boolean.class)).isTrue();
        // 기존 행·기존 컬럼 값 그대로, 새 컬럼은 0·NULL
        assertThat(jdbcTemplate.queryForList(OLD_COLUMNS_ROW_SQL, String.class)).isEqualTo(rowsBefore);
        assertThat(jdbcTemplate.queryForList("SELECT token_version FROM users ORDER BY id", Long.class))
                .containsExactly(0L, 0L);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE email_verified_at IS NOT NULL",
                Integer.class)).isZero();
        // 컬럼: 기존 그대로 + 새 두 개
        List<String> expectedColumns = new ArrayList<>(columnsBefore);
        expectedColumns.add("token_version bigint NO 0");
        expectedColumns.add("email_verified_at timestamp with time zone YES -");
        assertThat(usersColumns()).containsExactlyElementsOf(expectedColumns);
        // 제약: 기존 그대로 + ck_users_token_version 하나
        List<String> expectedConstraints = new ArrayList<>(constraintsBefore);
        expectedConstraints.add("users ck_users_token_version CHECK ((token_version >= 0))");
        assertThat(jdbcTemplate.queryForList(CONSTRAINTS_SQL, String.class))
                .containsExactlyInAnyOrderElementsOf(expectedConstraints);

        // 다시 migrate해도 V7까지는 추가로 적용되는 버전이 없다
        assertThat(v7.migrate().migrationsExecuted).isZero();
        assertThat(checksums(v7)).isEqualTo(after);

        // 다른 테스트가 쓰는 최신 스키마로 되돌린다(V8 이후). V1~V7 체크섬은 그대로다
        flyway.migrate();
        flyway.validate();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(checksums(flyway)).containsAllEntriesOf(after);
    }

    @Test
    void negativeOrNullTokenVersionIsRejectedAndDefaultsApply() {
        long id = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) "
                + "VALUES ('new@example.com', 'x', 'ROLE_USER') RETURNING id", Long.class);
        assertThat(jdbcTemplate.queryForMap("SELECT token_version, email_verified_at FROM users WHERE id = ?", id))
                .containsEntry("token_version", 0L).containsEntry("email_verified_at", null);

        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO users (email, password_hash, role, token_version) "
                + "VALUES ('neg@example.com', 'x', 'ROLE_USER', -1)")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO users (email, password_hash, role, token_version) "
                + "VALUES ('null@example.com', 'x', 'ROLE_USER', NULL)")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET token_version = -1 WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE users SET token_version = NULL WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, id)).isZero();
        // BIGINT 상한까지는 허용, email_verified_at은 NULL·값 모두 허용
        jdbcTemplate.update("UPDATE users SET token_version = 9223372036854775807, email_verified_at = now() WHERE id = ?", id);
        jdbcTemplate.update("UPDATE users SET email_verified_at = NULL WHERE id = ?", id);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, id)).isEqualTo(1);
    }
}
