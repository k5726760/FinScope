package com.soloproject.backend.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 테스트가 개발용 DB에 접근하지 못하게 막는다 (AGENTS §9.4 테스트 DB 격리).
 * <p>
 * 통합 테스트는 로컬 PostgreSQL의 <b>테스트 전용 DB와 테스트 전용 계정</b>만 쓴다. 아래 조건을 하나라도
 * 어기면 Spring 컨텍스트(그리고 Flyway)가 DB에 접속하기 <b>전에</b> 테스트를 실패시킨다.
 * <ul>
 *   <li>접속 정보는 {@code TEST_DB_URL}, {@code TEST_DB_USERNAME}, {@code TEST_DB_PASSWORD}에서만 읽는다.</li>
 *   <li>DB 이름과 계정 이름은 {@value #REQUIRED_SUFFIX}로 끝나야 한다. 계정은 {@code postgres}일 수 없다.</li>
 *   <li>실제 접속한 {@code current_database()}, {@code current_user}도 같은 규칙을 만족하고, 슈퍼유저가 아니어야 한다.</li>
 * </ul>
 * <b>추가 보호 (2026-12-08, P6-7d 데이터 삭제 사고 재발 방지)</b>
 * <ul>
 *   <li>DB 금지 실행: 시스템 속성 {@value #DB_ACCESS_PROPERTY}={@value #DB_ACCESS_FORBIDDEN}(Gradle {@code unitTest} 작업)이면
 *       접속 정보 확인·JDBC 접속·세션 검사·파괴적 작업 모두 접속 전에 실패한다.</li>
 *   <li>파괴적 작업({@link #assertDestructiveAllowed}): TRUNCATE·Flyway clean·DROP 직전에 <b>그 작업을 실행할 연결</b>로 검사한다.
 *       접속 규칙에 더해 DB·계정이 정확히 {@value #DESTRUCTIVE_DATABASE}/{@value #DESTRUCTIVE_USER}이고, 수동 검증 DB가 아니며,
 *       DB 주석에 보존 표식({@value #PRESERVE_MARKER_PREFIX}…)이 없어야 한다. 표식을 읽지 못하면 실패한다.</li>
 * </ul>
 */
public final class TestDatabaseGuard {

    public static final String REQUIRED_SUFFIX = "_test";
    public static final String ENV_URL = "TEST_DB_URL";
    public static final String ENV_USERNAME = "TEST_DB_USERNAME";
    public static final String ENV_PASSWORD = "TEST_DB_PASSWORD";

    /** Gradle {@code unitTest} 작업이 지정하는 DB 금지 시스템 속성 */
    public static final String DB_ACCESS_PROPERTY = "soloproject.test.db";
    public static final String DB_ACCESS_FORBIDDEN = "forbidden";
    /** 자동 테스트 초기화(TRUNCATE·Flyway clean)를 허용하는 유일한 DB·계정 (AGENTS §9.4) */
    public static final String DESTRUCTIVE_DATABASE = "soloproject_test";
    public static final String DESTRUCTIVE_USER = "soloproject_test";
    /** 수동 검증 DB·계정 이름 표지 (예: soloproject_manual). 자동 테스트는 접속·초기화하지 않는다 */
    public static final String MANUAL_MARKER = "_manual";
    /** DB 주석이 이 접두사로 시작하면 파괴적 작업을 거부한다 (예: {@code PRESERVE:manual-verification}) */
    public static final String PRESERVE_MARKER_PREFIX = "PRESERVE";

    private static final Pattern PG_URL =
            Pattern.compile("^jdbc:postgresql://[^/?#]+/([^/?#]+)(?:[?#].*)?$", Pattern.CASE_INSENSITIVE);

    private TestDatabaseGuard() {
    }

    /** 테스트 전용 DB 접속 정보 */
    public record TestDbSettings(String url, String username, String password) {
        @Override
        public String toString() { // 비밀번호를 로그·예외 메시지에 남기지 않는다 (AGENTS §5)
            return "TestDbSettings[url=" + url + ", username=" + username + ", password=***]";
        }
    }

    /** 환경 변수에서 접속 정보를 읽고 이름 규칙을 검사한다. */
    public static TestDbSettings settingsFrom(Map<String, String> env) {
        String url = env.get(ENV_URL);
        String username = env.get(ENV_USERNAME);
        String password = env.get(ENV_PASSWORD);
        if (isBlank(url) || isBlank(username) || password == null) {
            throw new IllegalStateException("테스트 전용 DB 접속 정보가 없습니다. " + ENV_URL + ", " + ENV_USERNAME
                    + ", " + ENV_PASSWORD + " 환경 변수 또는 저장소 루트의 .env.test가 필요합니다. "
                    + "준비: scripts/db/setup-test-db.ps1 (README의 테스트 DB 준비 참고)");
        }
        assertSafeConfig(url, username);
        return new TestDbSettings(url, username, password);
    }

    /** 접속하기 전에 URL의 DB 이름과 계정 이름을 검사한다. */
    public static void assertSafeConfig(String jdbcUrl, String username) {
        String database = databaseName(jdbcUrl);
        requireTestName("DB 이름", database);
        requireTestName("계정 이름", username);
        if ("postgres".equalsIgnoreCase(username)) {
            throw new IllegalStateException("테스트는 postgres 계정으로 실행할 수 없습니다.");
        }
    }

    /** 실제로 접속한 세션의 DB·계정·권한을 검사한다. */
    public static void assertSafeSession(String currentDatabase, String currentUser, boolean superuser) {
        requireTestName("접속한 DB", currentDatabase);
        requireTestName("접속한 계정", currentUser);
        if (superuser) {
            throw new IllegalStateException("테스트 계정이 슈퍼유저입니다. 테스트 전용 일반 계정을 쓰세요: " + currentUser);
        }
    }

    /** 직접 JDBC로 접속해 세션을 검사한다. Spring 컨텍스트를 만들기 전에 호출한다. */
    public static void verifyByConnecting(TestDbSettings settings) {
        requireDatabaseAccessAllowed();
        try (Connection connection = DriverManager.getConnection(settings.url(), settings.username(), settings.password())) {
            verifyConnection(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("테스트 전용 DB에 접속할 수 없습니다: " + settings + " (" + e.getSQLState() + ")", e);
        }
    }

    /** 이미 열린 연결(예: Spring DataSource)의 세션을 검사한다. */
    public static void verifyConnection(Connection connection) throws SQLException {
        requireDatabaseAccessAllowed();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT current_database(), current_user, r.rolsuper "
                             + "FROM pg_roles r WHERE r.rolname = current_user")) {
            if (!rs.next()) {
                throw new IllegalStateException("현재 계정 정보를 확인할 수 없습니다.");
            }
            assertSafeSession(rs.getString(1), rs.getString(2), rs.getBoolean(3));
        }
    }

    /** DB 금지 실행(Gradle {@code unitTest})이면 접속 전에 실패한다. 테스트 DB를 쓰는 모든 공통 경로의 첫 문장이다 */
    public static void requireDatabaseAccessAllowed() {
        requireDatabaseAccessAllowed(System::getProperty);
    }

    static void requireDatabaseAccessAllowed(UnaryOperator<String> systemProperties) {
        String value = systemProperties.apply(DB_ACCESS_PROPERTY);
        if (value != null && DB_ACCESS_FORBIDDEN.equalsIgnoreCase(value.trim())) {
            throw new IllegalStateException("DB를 쓰지 않는 테스트 실행(" + DB_ACCESS_PROPERTY + "=" + DB_ACCESS_FORBIDDEN
                    + ", Gradle unitTest)에서 DB 접근을 시도했습니다. DB 테스트는 @Tag(\"db\")가 붙은 PostgresIntegrationTest 기반으로 "
                    + "integrationTest 또는 test 작업에서만 실행합니다.");
        }
    }

    /**
     * 파괴적 작업(TRUNCATE·Flyway clean·DROP) 직전 검사. 반드시 <b>그 작업을 실행할 연결</b>(또는 같은 DataSource의 연결)을 넘긴다.
     * 하나라도 확인하지 못하면 예외를 던지고 호출자는 파괴적 작업을 실행하지 않는다.
     */
    public static void assertDestructiveAllowed(Connection connection) throws SQLException {
        assertDestructiveAllowed(connection, System::getProperty);
    }

    static void assertDestructiveAllowed(Connection connection, UnaryOperator<String> systemProperties)
            throws SQLException {
        requireDatabaseAccessAllowed(systemProperties);
        if (connection == null) {
            throw new IllegalStateException("파괴적 작업을 검사할 연결이 없습니다.");
        }
        String database;
        String user;
        boolean superuser;
        boolean commentRowFound;
        String comment;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT current_database(), current_user, r.rolsuper, "
                             + "(SELECT shobj_description(d.oid, 'pg_database') FROM pg_database d "
                             + "  WHERE d.datname = current_database()), "
                             + "EXISTS (SELECT 1 FROM pg_database d WHERE d.datname = current_database()) "
                             + "FROM pg_roles r WHERE r.rolname = current_user")) {
            if (!rs.next()) {
                throw new IllegalStateException("현재 계정 정보를 확인할 수 없어 파괴적 작업을 거부합니다.");
            }
            database = rs.getString(1);
            user = rs.getString(2);
            superuser = rs.getBoolean(3);
            comment = rs.getString(4);
            commentRowFound = rs.getBoolean(5);
        }
        assertDestructiveTarget(database, user, superuser, commentRowFound, comment);
    }

    /** 파괴적 작업 대상 판정 (DB 없이 단위 테스트 가능) */
    static void assertDestructiveTarget(String database, String user, boolean superuser, boolean commentRowFound,
                                        String comment) {
        assertSafeSession(database, user, superuser);
        if (containsIgnoreCase(database, MANUAL_MARKER) || containsIgnoreCase(user, MANUAL_MARKER)) {
            throw new IllegalStateException("수동 검증 DB·계정에는 파괴적 작업을 하지 않습니다: " + database + "/" + user);
        }
        if (!DESTRUCTIVE_DATABASE.equals(database) || !DESTRUCTIVE_USER.equals(user)) {
            throw new IllegalStateException("자동 테스트 초기화는 " + DESTRUCTIVE_DATABASE + "/" + DESTRUCTIVE_USER
                    + "에서만 허용합니다: " + database + "/" + user);
        }
        if (!commentRowFound) {
            throw new IllegalStateException("DB 보존 표식을 확인할 수 없어 파괴적 작업을 거부합니다: " + database);
        }
        if (comment != null && comment.strip().toUpperCase(Locale.ROOT).startsWith(PRESERVE_MARKER_PREFIX)) {
            throw new IllegalStateException("DB에 보존 표식이 있어 파괴적 작업을 거부합니다: " + database
                    + " (표식은 사용자 승인 없이 지우지 않는다)");
        }
    }

    private static boolean containsIgnoreCase(String value, String part) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(part);
    }

    static String databaseName(String jdbcUrl) {
        Matcher m = jdbcUrl == null ? null : PG_URL.matcher(jdbcUrl);
        if (m == null || !m.matches()) {
            throw new IllegalStateException("PostgreSQL JDBC URL 형식이 아닙니다: " + jdbcUrl);
        }
        return m.group(1);
    }

    private static void requireTestName(String what, String value) {
        if (value == null || !value.toLowerCase(Locale.ROOT).endsWith(REQUIRED_SUFFIX)) {
            throw new IllegalStateException(what + "이(가) '" + REQUIRED_SUFFIX + "'로 끝나지 않습니다: " + value
                    + " — 개발용 DB 보호를 위해 테스트를 중단합니다.");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
