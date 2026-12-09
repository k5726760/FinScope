package com.soloproject.backend.support;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.function.UnaryOperator;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

/**
 * 단위 테스트(DB 없음, 모의 연결): 2026-12-08 추가 보호 — DB 금지 실행, 파괴적 작업 대상 판정, 보존 표식, 확인 실패 시 거부,
 * 검사 실패 시 파괴적 문장 미실행 (AGENTS §9.4). 실제 DB 주석·권한은 바꾸지 않는다.
 */
class TestDatabaseGuardDestructiveTest {

    private static final UnaryOperator<String> NO_PROPS = k -> null;
    private static final UnaryOperator<String> FORBIDDEN =
            k -> TestDatabaseGuard.DB_ACCESS_PROPERTY.equals(k) ? "forbidden" : null;

    // ------------------------------------------------------------------ DB 금지 실행 (unitTest)

    @Test
    void forbiddenPropertyRejectsBeforeAnyConnection() {
        assertThatThrownBy(() -> TestDatabaseGuard.requireDatabaseAccessAllowed(FORBIDDEN))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("soloproject.test.db=forbidden");
        assertThatThrownBy(() -> TestDatabaseGuard.requireDatabaseAccessAllowed(
                k -> TestDatabaseGuard.DB_ACCESS_PROPERTY.equals(k) ? " FORBIDDEN " : null))
                .isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> TestDatabaseGuard.requireDatabaseAccessAllowed(NO_PROPS)).doesNotThrowAnyException();
        assertThatCode(() -> TestDatabaseGuard.requireDatabaseAccessAllowed(
                k -> TestDatabaseGuard.DB_ACCESS_PROPERTY.equals(k) ? "allowed" : null)).doesNotThrowAnyException();
    }

    @Test
    void forbiddenPropertyRejectsDestructiveCheckWithoutTouchingTheConnection() throws Exception {
        Connection connection = mock(Connection.class);
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveAllowed(connection, FORBIDDEN))
                .isInstanceOf(IllegalStateException.class);
        verify(connection, never()).createStatement();
    }

    // ------------------------------------------------------------------ 대상 판정

    @Test
    void allowsOnlyTheApprovedAutomatedTestDatabaseAndAccount() {
        assertThatCode(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_test", false, true,
                null)).doesNotThrowAnyException();
        assertThatCode(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_test", false, true,
                "automated test database")).doesNotThrowAnyException();
    }

    @Test
    void rejectsWrongDatabaseName() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject", "soloproject_test", false, true,
                null)).isInstanceOf(IllegalStateException.class);
        // 접미사 규칙은 통과하지만 승인된 자동 테스트 DB가 아니다
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("other_test", "soloproject_test", false, true,
                null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("soloproject_test");
    }

    @Test
    void rejectsWrongUser() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "postgres", false, true,
                null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "app_test", false, true,
                null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("soloproject_test");
    }

    @Test
    void rejectsSuperuser() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_test", true,
                true, null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("슈퍼유저");
    }

    @Test
    void rejectsManualVerificationDatabaseAndAccount() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_manual", "soloproject_manual",
                false, true, null)).isInstanceOf(IllegalStateException.class);
        // _test로 끝나도 수동 표지가 있으면 거부한다
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_manual_test", "soloproject_test",
                false, true, null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("수동 검증");
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_manual_test",
                false, true, null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("수동 검증");
    }

    @Test
    void rejectsPreserveMarker() {
        for (String comment : new String[] {"PRESERVE:manual-verification", "preserve:swagger", "  PRESERVE"}) {
            assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_test",
                    false, true, comment)).as(comment).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("보존 표식");
        }
    }

    @Test
    void rejectsWhenTheMarkerCannotBeRead() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveTarget("soloproject_test", "soloproject_test", false,
                false, null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("확인할 수 없어");
    }

    // ------------------------------------------------------------------ 모의 연결: 조회 경로

    private static Connection connectionReturning(Map<String, Object> row) throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(rs);
        if (row == null) {
            when(rs.next()).thenReturn(false);
        } else {
            when(rs.next()).thenReturn(true, false);
            when(rs.getString(1)).thenReturn((String) row.get("db"));
            when(rs.getString(2)).thenReturn((String) row.get("user"));
            when(rs.getBoolean(3)).thenReturn((Boolean) row.get("super"));
            when(rs.getString(4)).thenReturn((String) row.get("comment"));
            when(rs.getBoolean(5)).thenReturn((Boolean) row.get("found"));
        }
        return connection;
    }

    @Test
    void readsTheMarkerFromTheGivenConnection() throws Exception {
        Connection ok = connectionReturning(Map.of("db", "soloproject_test", "user", "soloproject_test", "super", false,
                "found", true));
        assertThatCode(() -> TestDatabaseGuard.assertDestructiveAllowed(ok, NO_PROPS)).doesNotThrowAnyException();

        Connection preserved = connectionReturning(Map.of("db", "soloproject_test", "user", "soloproject_test",
                "super", false, "found", true, "comment", "PRESERVE:manual-verification"));
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveAllowed(preserved, NO_PROPS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("보존 표식");
    }

    @Test
    void rejectsWhenNoRowOrQueryFails() throws Exception {
        Connection noRow = connectionReturning(null);
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveAllowed(noRow, NO_PROPS))
                .isInstanceOf(IllegalStateException.class);

        Connection failing = mock(Connection.class);
        when(failing.createStatement()).thenThrow(new SQLException("permission denied", "42501"));
        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveAllowed(failing, NO_PROPS))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> TestDatabaseGuard.assertDestructiveAllowed(null, NO_PROPS))
                .isInstanceOf(IllegalStateException.class);
    }

    // ------------------------------------------------------------------ 검사 실패 시 파괴적 문장 미실행

    /** 보존 표식이 있는 연결: 검사 조회만 하고 TRUNCATE·DROP 문장은 보내지 않는다 */
    @Test
    void guardedResetDoesNotSendTheDestructiveStatementWhenTheCheckFails() throws Exception {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet session = mock(ResultSet.class);
        ResultSet destructive = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("shobj_description") ? destructive : session;
        });
        when(session.next()).thenReturn(true, false);
        when(session.getString(1)).thenReturn("soloproject_test");
        when(session.getString(2)).thenReturn("soloproject_test");
        when(session.getBoolean(3)).thenReturn(false);
        when(destructive.next()).thenReturn(true, false);
        when(destructive.getString(1)).thenReturn("soloproject_test");
        when(destructive.getString(2)).thenReturn("soloproject_test");
        when(destructive.getBoolean(3)).thenReturn(false);
        when(destructive.getString(4)).thenReturn("PRESERVE:manual-verification");
        when(destructive.getBoolean(5)).thenReturn(true);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        // 이 단위 테스트 JVM에 DB 금지 속성이 있을 수 있다(unitTest). 그때는 그 속성 때문에 더 일찍 거부된다 — 어느 쪽이든 문장은 없다
        assertThatThrownBy(() -> GuardedDatabaseReset.truncateAllExceptFlywayHistory(dataSource))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> GuardedDatabaseReset.executeDestructive(dataSource, "DROP INDEX x"))
                .isInstanceOf(IllegalStateException.class);
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }
}
