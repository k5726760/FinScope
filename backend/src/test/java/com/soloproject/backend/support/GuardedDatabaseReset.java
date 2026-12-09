package com.soloproject.backend.support;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;

/**
 * 테스트의 파괴적 DB 작업(TRUNCATE·Flyway clean·DROP)을 실행하는 유일한 경로 (2026-12-08, AGENTS §9.4).
 * <ul>
 *   <li>TRUNCATE·DROP: DataSource에서 연결 <b>하나</b>를 얻어 {@link TestDatabaseGuard#assertDestructiveAllowed}로 검사하고,
 *       <b>같은 연결</b>로 실행한다. 검사가 실패하면 문장을 보내지 않는다.</li>
 *   <li>Flyway clean: Flyway API는 연결을 넘겨받지 않으므로, Flyway 설정이 실제로 쓰는 DataSource 객체에서 연결을 얻어 검사한다
 *       (같은 DataSource → 같은 URL·계정). 정리 대상 스키마가 기본(public)인지도 확인한다. 실패하면 clean을 부르지 않는다.</li>
 * </ul>
 */
public final class GuardedDatabaseReset {

    private static final String LIST_TABLES = "SELECT quote_ident(tablename) FROM pg_tables "
            + "WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'";

    private GuardedDatabaseReset() {
    }

    /** flyway_schema_history를 뺀 public 테이블 전부를 TRUNCATE ... RESTART IDENTITY CASCADE (기존 공통 초기화와 같은 문장) */
    public static void truncateAllExceptFlywayHistory(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
            TestDatabaseGuard.assertDestructiveAllowed(connection);
            List<String> tables = new ArrayList<>();
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(LIST_TABLES)) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            if (!tables.isEmpty()) {
                execute(connection, "TRUNCATE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
            }
        }
    }

    /** 지정한 파괴적 문장 하나(측정용 TRUNCATE·DROP INDEX)를 검사한 연결로 실행한다 */
    public static void executeDestructive(DataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
            TestDatabaseGuard.assertDestructiveAllowed(connection);
            execute(connection, sql);
        }
    }

    /** Flyway clean: Flyway 설정의 DataSource 연결로 검사한 뒤에만 clean한다 */
    public static void clean(Flyway flyway) throws SQLException {
        String[] schemas = flyway.getConfiguration().getSchemas();
        if (schemas.length > 1 || (schemas.length == 1 && !"public".equals(schemas[0]))) {
            throw new IllegalStateException("Flyway clean 대상 스키마가 public이 아닙니다: " + String.join(",", schemas));
        }
        String defaultSchema = flyway.getConfiguration().getDefaultSchema();
        if (defaultSchema != null && !"public".equals(defaultSchema)) {
            throw new IllegalStateException("Flyway 기본 스키마가 public이 아닙니다: " + defaultSchema);
        }
        DataSource dataSource = flyway.getConfiguration().getDataSource();
        if (dataSource == null) {
            throw new IllegalStateException("Flyway DataSource를 확인할 수 없어 clean을 거부합니다.");
        }
        try (Connection connection = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
            TestDatabaseGuard.assertDestructiveAllowed(connection);
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery("SELECT current_schema()")) {
                if (!rs.next() || !"public".equals(rs.getString(1))) {
                    throw new IllegalStateException("Flyway 연결의 기본 스키마가 public이 아닙니다.");
                }
            }
        }
        flyway.clean();
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute(sql);
        }
    }
}
