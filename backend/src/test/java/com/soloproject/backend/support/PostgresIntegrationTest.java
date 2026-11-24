package com.soloproject.backend.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soloproject.backend.support.TestDatabaseGuard.TestDbSettings;

/**
 * 통합 테스트 공통 기반 (AGENTS §8, §9.4).
 * <ul>
 *   <li>로컬 PostgreSQL의 테스트 전용 DB·계정만 쓴다. 접속 정보는 {@code TEST_DB_*} 환경 변수에서만 읽는다.</li>
 *   <li>Spring 컨텍스트·Flyway가 접속하기 전에 {@link TestDatabaseGuard}로 DB·계정을 검사한다.</li>
 *   <li>DB 주소는 {@link DynamicPropertySource}로 주입해 application.yml·환경 변수의 개발 DB 설정을 덮어쓴다.</li>
 *   <li>각 테스트 전에 접속 세션을 다시 검사하고 모든 테이블을 TRUNCATE ... RESTART IDENTITY CASCADE로 비운다
 *       (flyway_schema_history 제외).</li>
 *   <li>동시성·아웃박스 테스트를 위해 {@code @Transactional} 롤백 방식을 쓰지 않는다.</li>
 * </ul>
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class PostgresIntegrationTest {

    /** JVM당 한 번만 검사한다. 실패하면 모든 통합 테스트가 실패한다. */
    protected static final TestDbSettings TEST_DB = verifyOnce();

    private static TestDbSettings verifyOnce() {
        TestDbSettings settings = TestDatabaseGuard.settingsFrom(System.getenv());
        TestDatabaseGuard.verifyByConnecting(settings);
        return settings;
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TEST_DB::url);
        registry.add("spring.datasource.username", TEST_DB::username);
        registry.add("spring.datasource.password", TEST_DB::password);
        // Flyway는 이 DataSource를 쓴다. SPRING_FLYWAY_* 환경 변수는 build.gradle의 test 작업이 제거하고,
        // FlywayMigrationTest가 Flyway의 실제 접속 세션을 다시 검사한다.
        // JWT 비밀키는 저장소에 두지 않고 테스트 JVM마다 무작위로 만든다 (AGENTS §5)
        registry.add("app.jwt.secret", () -> TEST_JWT_SECRET);
        registry.add("app.cors.allowed-origins", () -> TEST_CORS_ORIGIN);
    }

    protected static final String TEST_JWT_SECRET = randomSecret();
    protected static final String TEST_CORS_ORIGIN = "http://localhost:5173";

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @BeforeEach
    void guardAndCleanDatabase() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT quote_ident(tablename) FROM pg_tables "
                        + "WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'",
                String.class);
        if (!tables.isEmpty()) {
            jdbcTemplate.execute("TRUNCATE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
        }
    }
}
