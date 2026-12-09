package com.soloproject.backend.global.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

/**
 * 실제 연결이 어느 DB·계정·서버에 붙었는지 읽는다 (읽기 전용 SELECT 1회, 2026-12-08 승인).
 * 연결 상태(자동 커밋·읽기 전용·search_path)는 바꾸지 않는다. Flyway가 넘긴 연결은 닫지 않는다.
 * 조회에 실패하거나 행이 없으면 예외를 던진다. "확인 못 함"을 "통과"로 바꾸는 경로는 없다.
 */
public final class DatabaseTargetProbe {

    /** 세션 정보. {@code host()}는 주소의 마스크 표기를 뗀다. 유닉스 소켓 연결이면 주소·포트가 NULL이다. */
    static final String SQL = "SELECT current_database(), current_user, session_user, "
            + "(SELECT r.rolsuper FROM pg_catalog.pg_roles r WHERE r.rolname = current_user), "
            + "(SELECT r.rolsuper FROM pg_catalog.pg_roles r WHERE r.rolname = session_user), "
            + "pg_catalog.host(pg_catalog.inet_server_addr()), pg_catalog.inet_server_port()";

    private DatabaseTargetProbe() {
    }

    /** 관찰 결과. 값이 NULL이면 그대로 null로 둔다(판정은 {@link DatabaseTargetPolicy}가 거부). */
    public record Observation(String database, String currentUser, String sessionUser, Boolean currentUserSuperuser,
                              Boolean sessionUserSuperuser, String serverAddress, Integer serverPort) {
    }

    /** DataSource에서 새 연결 하나를 얻어 확인하고 닫는다. */
    public static Observation observe(DataSource dataSource) {
        if (dataSource == null) {
            throw new DatabaseGuardException("Flyway DataSource가 없어 연결 대상을 확인할 수 없습니다.");
        }
        try (Connection connection = dataSource.getConnection()) {
            return observe(connection);
        } catch (SQLException e) {
            throw new DatabaseGuardException("연결 대상 확인용 DB 연결에 실패했습니다(SQLSTATE " + e.getSQLState() + ").", e);
        }
    }

    /** 주어진 연결로 확인한다. 연결은 닫지 않는다(Flyway 콜백 연결 등). */
    public static Observation observe(Connection connection) {
        if (connection == null) {
            throw new DatabaseGuardException("연결이 없어 연결 대상을 확인할 수 없습니다.");
        }
        try (PreparedStatement ps = connection.prepareStatement(SQL); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new DatabaseGuardException("연결 대상 확인 결과가 없습니다.");
            }
            String database = rs.getString(1);
            String currentUser = rs.getString(2);
            String sessionUser = rs.getString(3);
            Boolean currentSuper = nullableBoolean(rs, 4);
            Boolean sessionSuper = nullableBoolean(rs, 5);
            String address = rs.getString(6);
            Integer port = nullableInt(rs, 7);
            if (rs.next()) {
                throw new DatabaseGuardException("연결 대상 확인 결과가 한 행이 아닙니다.");
            }
            return new Observation(database, currentUser, sessionUser, currentSuper, sessionSuper, address, port);
        } catch (SQLException e) {
            throw new DatabaseGuardException("연결 대상 확인 조회에 실패했습니다(SQLSTATE " + e.getSQLState() + ").", e);
        }
    }

    private static Boolean nullableBoolean(ResultSet rs, int column) throws SQLException {
        boolean v = rs.getBoolean(column);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, int column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }
}
