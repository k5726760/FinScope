package com.soloproject.backend.global.db;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.sql.DataSource;

import com.soloproject.backend.global.db.DatabaseTargetProbe.Observation;

/**
 * DB 보호 장치 단위 테스트 전용 가짜 JDBC (2026-12-08). 네트워크·드라이버를 쓰지 않는 java.lang.reflect.Proxy다.
 * <ul>
 *   <li>{@link DatabaseTargetProbe#SQL}에는 주어진 관찰값 한 행으로 답한다.</li>
 *   <li>그 밖의 조회에는 "PostgreSQL 16.4" 문자열 한 행(또는 빈 결과)으로 답하고, 보낸 SQL을 모두 기록한다.</li>
 *   <li>메타데이터는 PostgreSQL 16.4로 보인다(Flyway가 DB 종류를 판별하도록).</li>
 * </ul>
 * 실제 PostgreSQL에 접속하지 않는다. 기록한 SQL로 "보호 검사 전에 Flyway SQL·DDL이 나가지 않았는지"를 확인한다.
 */
final class FakeJdbc {

    final List<String> sql = Collections.synchronizedList(new ArrayList<>());
    int connectionsOpened;
    private final Observation observation;
    private final SQLException probeFailure;

    private FakeJdbc(Observation observation, SQLException probeFailure) {
        this.observation = observation;
        this.probeFailure = probeFailure;
    }

    static FakeJdbc answering(Observation observation) {
        return new FakeJdbc(observation, null);
    }

    static FakeJdbc failingProbe(SQLException failure) {
        return new FakeJdbc(null, failure);
    }

    static Observation target(String database, String user) {
        return new Observation(database, user, user, false, false, "127.0.0.1", 5432);
    }

    /** 보호 검사 조회가 아닌 SQL(= Flyway·앱이 보낸 SQL) */
    List<String> otherSql() {
        synchronized (sql) {
            return sql.stream().filter(s -> !s.equals(DatabaseTargetProbe.SQL)).toList();
        }
    }

    long probeCount() {
        synchronized (sql) {
            return sql.stream().filter(s -> s.equals(DatabaseTargetProbe.SQL)).count();
        }
    }

    boolean anyDdlOrWrite() {
        synchronized (sql) {
            return sql.stream().map(s -> s.strip().toUpperCase())
                    .anyMatch(s -> s.startsWith("CREATE") || s.startsWith("ALTER") || s.startsWith("DROP")
                            || s.startsWith("INSERT") || s.startsWith("UPDATE") || s.startsWith("DELETE")
                            || s.startsWith("TRUNCATE"));
        }
    }

    DataSource dataSource() {
        return proxy(DataSource.class, (p, m, a) -> switch (m.getName()) {
            case "getConnection" -> {
                connectionsOpened++;
                yield connection();
            }
            case "isWrapperFor" -> false;
            case "toString" -> "FakeJdbcDataSource";
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> defaultValue(m.getReturnType());
        });
    }

    Connection connection() {
        return proxy(Connection.class, (p, m, a) -> switch (m.getName()) {
            case "prepareStatement" -> statement(PreparedStatement.class, (String) a[0]);
            case "createStatement" -> statement(Statement.class, null);
            case "getMetaData" -> metaData(p);
            case "getAutoCommit", "isValid" -> true;
            case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
            case "getCatalog" -> observation == null ? "unknown" : observation.database();
            case "getSchema" -> "public";
            case "isClosed", "isReadOnly", "isWrapperFor" -> false;
            case "toString" -> "FakeJdbcConnection";
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> defaultValue(m.getReturnType());
        });
    }

    private DatabaseMetaData metaData(Object connection) {
        return proxy(DatabaseMetaData.class, (p, m, a) -> switch (m.getName()) {
            case "getDatabaseProductName" -> "PostgreSQL";
            case "getDatabaseProductVersion" -> "16.4";
            case "getDatabaseMajorVersion" -> 16;
            case "getDatabaseMinorVersion" -> 4;
            case "getDriverName" -> "PostgreSQL JDBC Driver";
            case "getDriverVersion" -> "42.7.0";
            case "getDriverMajorVersion" -> 42;
            case "getDriverMinorVersion" -> 7;
            case "getURL" -> "jdbc:postgresql://localhost:5432/fake";
            case "getUserName" -> observation == null ? "unknown" : observation.currentUser();
            case "getConnection" -> connection;
            case "getTables", "getColumns", "getSchemas", "getPrimaryKeys" -> emptyResultSet();
            case "toString" -> "FakeJdbcMetaData";
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> defaultValue(m.getReturnType());
        });
    }

    private <T extends Statement> T statement(Class<T> type, String preparedSql) {
        String[] last = {preparedSql};
        return proxy(type, (p, m, a) -> switch (m.getName()) {
            case "executeQuery" -> {
                String q = a != null && a.length > 0 ? (String) a[0] : last[0];
                sql.add(q);
                yield answer(q);
            }
            case "execute" -> {
                String q = a != null && a.length > 0 ? (String) a[0] : last[0];
                last[0] = q;
                sql.add(q);
                yield !DatabaseTargetProbe.SQL.equals(q) ? isQuery(q) : true;
            }
            case "executeUpdate", "executeLargeUpdate" -> {
                String q = a != null && a.length > 0 ? (String) a[0] : last[0];
                sql.add(q);
                yield m.getReturnType() == long.class ? 0L : 0;
            }
            case "getResultSet" -> answer(last[0]);
            case "getUpdateCount" -> -1;
            case "getMoreResults" -> false;
            case "getWarnings" -> null;
            case "isClosed" -> false;
            case "toString" -> "FakeJdbcStatement";
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> defaultValue(m.getReturnType());
        });
    }

    private static boolean isQuery(String q) {
        String s = q.strip().toUpperCase();
        return s.startsWith("SELECT") || s.startsWith("SHOW") || s.startsWith("WITH");
    }

    private ResultSet answer(String q) throws SQLException {
        if (DatabaseTargetProbe.SQL.equals(q)) {
            if (probeFailure != null) {
                throw probeFailure;
            }
            return observationRow();
        }
        return q != null && q.toLowerCase().contains("flyway_schema_history") ? emptyResultSet() : textRow("PostgreSQL 16.4");
    }

    private ResultSet observationRow() {
        Object[] row = observation == null ? null : new Object[] {observation.database(), observation.currentUser(),
                observation.sessionUser(), observation.currentUserSuperuser(), observation.sessionUserSuperuser(),
                observation.serverAddress(), observation.serverPort()};
        return rows(row == null ? List.of() : List.<Object[]>of(row));
    }

    private ResultSet textRow(String value) {
        return rows(List.<Object[]>of(new Object[] {value}));
    }

    private ResultSet emptyResultSet() {
        return rows(List.of());
    }

    private ResultSet rows(List<Object[]> rows) {
        int[] index = {-1};
        Object[] lastValue = {null};
        return proxy(ResultSet.class, (p, m, a) -> {
            switch (m.getName()) {
                case "next":
                    index[0]++;
                    return index[0] < rows.size();
                case "getString", "getObject", "getBoolean", "getInt", "getLong": {
                    Object v = null;
                    if (index[0] >= 0 && index[0] < rows.size() && a[0] instanceof Integer col) {
                        Object[] r = rows.get(index[0]);
                        v = col >= 1 && col <= r.length ? r[col - 1] : null;
                    }
                    lastValue[0] = v;
                    return switch (m.getName()) {
                        case "getString" -> v == null ? null : v.toString();
                        case "getBoolean" -> v instanceof Boolean b && b;
                        case "getInt" -> v instanceof Number n ? n.intValue() : 0;
                        case "getLong" -> v instanceof Number n ? n.longValue() : 0L;
                        default -> v;
                    };
                }
                case "wasNull":
                    return lastValue[0] == null;
                case "isClosed":
                    return false;
                case "toString":
                    return "FakeJdbcResultSet";
                case "hashCode":
                    return System.identityHashCode(p);
                case "equals":
                    return p == a[0];
                default:
                    return defaultValue(m.getReturnType());
            }
        });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == double.class) {
            return 0.0d;
        }
        if (type == float.class) {
            return 0.0f;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(FakeJdbc.class.getClassLoader(), new Class<?>[] {type}, handler);
    }
}
