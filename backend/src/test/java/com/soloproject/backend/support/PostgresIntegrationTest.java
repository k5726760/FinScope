package com.soloproject.backend.support;

import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.maintenance.ServiceModeCache;
import com.soloproject.backend.maintenance.ServiceModeCacheTestAccess;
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
 *   <li>(PX X2) 계정 메일은 테스트 소스의 {@link CapturingAccountMailSender}로만 받는다({@code app.mail.sender=capture}, 실제 SMTP 없음).
 *       각 테스트 전에 메모리 요청 제한기와 캡처 메일을 비운다. DB 초기화 경로와는 별개다.</li>
 * </ul>
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(CapturingAccountMailSender.Config.class)
@Tag(PostgresIntegrationTest.DB_TAG)
public abstract class PostgresIntegrationTest {

    /**
     * DB 통합 테스트 태그 (2026-12-08). JUnit {@code @Tag}는 {@code @Inherited}라 이 클래스를 상속한 모든 클래스(HttpApiTest·
     * *TestSupport·다른 파일 안의 {@code @Nested} 클래스 포함)에 붙는다. Gradle {@code unitTest}는 제외, {@code integrationTest}는 포함.
     */
    public static final String DB_TAG = "db";

    /** JVM당 한 번만 검사한다. 실패하면 모든 통합 테스트가 실패한다. */
    protected static final TestDbSettings TEST_DB = verifyOnce();

    private static TestDbSettings verifyOnce() {
        TestDatabaseGuard.requireDatabaseAccessAllowed();   // unitTest(DB 금지)면 접속 정보를 읽기 전에 실패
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
        // PX X2: 운영 SMTP 구현 대신 테스트 캡처 구현만 쓴다. 발신 주소·링크 기준 주소는 테스트 전용 값이다.
        registry.add("app.mail.sender", () -> "capture");
        registry.add("app.mail.from", () -> TEST_MAIL_FROM);
        registry.add("app.frontend.base-url", () -> TEST_CORS_ORIGIN);
    }

    protected static final String TEST_MAIL_FROM = "no-reply@soloproject.test";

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

    @Autowired
    protected FixedWindowRateLimiter rateLimiter;

    @Autowired
    protected CapturingAccountMailSender capturedMail;

    @Autowired
    protected ServiceModeCache serviceModeCache;

    /**
     * 각 테스트 전 초기화. 2026-12-08부터 {@link GuardedDatabaseReset}이 연결 하나로 세션 검사·파괴적 작업 검사
     * ({@link TestDatabaseGuard#assertDestructiveAllowed}: soloproject_test 한정·보존 표식·수동 DB·unitTest 금지)를 한 뒤
     * <b>같은 연결</b>로 기존과 같은 TRUNCATE를 실행한다. 검사가 실패하면 TRUNCATE하지 않고 테스트가 실패한다.
     * <p>
     * 실행 순서: JUnit은 이 메서드(상위 클래스)를 하위 클래스의 {@code @BeforeEach}보다 먼저 실행한다.
     */
    @BeforeEach
    void guardAndCleanDatabase() throws SQLException {
        GuardedDatabaseReset.truncateAllExceptFlywayHistory(dataSource);
        restoreServiceModeDefaultRow();
    }

    /**
     * PX X9 E4 (테스트 전용): 공통 TRUNCATE가 V11의 service_mode 기본 행(id = 1, OFF)까지 비우므로 같은 초기화 안에서 되돌린다.
     * V11이 아직 적용되지 않은 상태(V1~V10 마이그레이션 테스트가 target으로 되돌린 직후)에는 테이블이 없으므로 아무것도 하지 않는다.
     * 운영 코드는 행이 없으면 UNKNOWN으로 판정하고 행을 만들지 않는다. 새 파괴적 경로가 아니다(INSERT ... ON CONFLICT DO NOTHING 하나).
     * 이어서 이 컨텍스트의 점검 상태 캐시를 비워 이전 테스트의 ON·UNKNOWN·과거 값이 넘어가지 않게 한다.
     */
    private void restoreServiceModeDefaultRow() {
        String table = jdbcTemplate.queryForObject("SELECT to_regclass('public.service_mode')::text", String.class);
        if (table != null) {
            jdbcTemplate.update("INSERT INTO service_mode (id, enabled, updated_at) VALUES (1, FALSE, now()) ON CONFLICT (id) DO NOTHING");
        }
        ServiceModeCacheTestAccess.reset(serviceModeCache);
    }

    /**
     * PX X2: 테스트 사이 메모리 상태 격리. 요청 제한기(개별 키·키 수·엔드포인트 전체 버킷·정책별 overflow 버킷)와 캡처 메일을 테스트마다 한 번 비운다.
     * 한 테스트 안의 요청 제한은 실제 수치 그대로다. DB 초기화·보호 경로는 건드리지 않는다.
     */
    @BeforeEach
    void resetInMemoryAccountState() {
        RateLimiterTestAccess.reset(rateLimiter);
        capturedMail.clear();
    }
}
