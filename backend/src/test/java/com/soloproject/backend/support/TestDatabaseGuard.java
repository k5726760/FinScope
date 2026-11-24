package com.soloproject.backend.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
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
 */
public final class TestDatabaseGuard {

    public static final String REQUIRED_SUFFIX = "_test";
    public static final String ENV_URL = "TEST_DB_URL";
    public static final String ENV_USERNAME = "TEST_DB_USERNAME";
    public static final String ENV_PASSWORD = "TEST_DB_PASSWORD";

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
        try (Connection connection = DriverManager.getConnection(settings.url(), settings.username(), settings.password())) {
            verifyConnection(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("테스트 전용 DB에 접속할 수 없습니다: " + settings + " (" + e.getSQLState() + ")", e);
        }
    }

    /** 이미 열린 연결(예: Spring DataSource)의 세션을 검사한다. */
    public static void verifyConnection(Connection connection) throws SQLException {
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
