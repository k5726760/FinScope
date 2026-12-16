package com.soloproject.backend.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.platform.commons.support.AnnotationSupport;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * DB 테스트 태그 누락 검사 (2026-12-08, AGENTS §9.4). <b>DB에 접속하지 않는다</b>: 테스트 클래스를 초기화하지 않고
 * ({@code Class.forName(name, false, ...)}) 어노테이션·상속만 본다. 그래서 PostgresIntegrationTest의 static 검사·접속이 일어나지 않는다.
 * <ul>
 *   <li>PostgresIntegrationTest를 상속한 모든 클래스(중첩 클래스 포함)에 {@code @Tag("db")}가 실제로 보인다(JUnit 기준 상속).</li>
 *   <li>{@code @SpringBootTest}가 (메타·상속 포함) 붙은 모든 클래스는 PostgresIntegrationTest를 상속한다.</li>
 *   <li>DB 접근 코드가 있는 테스트 소스 파일은 PostgresIntegrationTest 상속 클래스이거나, 검토된 DB 미사용 예외 목록에 있다.</li>
 * </ul>
 */
class DatabaseTestTaggingTest {

    private static final Path TEST_SOURCES = Path.of("src", "test", "java");
    /** 대소문자 무시: 상속받은 {@code jdbcTemplate}·{@code dataSource} 필드 사용도 잡는다 */
    private static final Pattern DB_ACCESS = Pattern.compile(
            "DriverManager|DataSource|JdbcTemplate|EntityManager|Flyway|jdbc:postgresql|createStatement|TEST_DB",
            Pattern.CASE_INSENSITIVE);

    /**
     * DB 접근 단어가 있지만 PostgresIntegrationTest를 상속하지 않는 파일과 그 이유 (검토 목록, 2026-12-08).
     * 새 항목은 실제로 DB에 접속하지 않는다는 것을 확인한 뒤에만 추가한다.
     */
    private static final Map<String, String> REVIEWED_NON_DB_FILES = Map.ofEntries(
            Map.entry("com/soloproject/backend/support/TestDatabaseGuard.java", "가드 자체(접속은 base·도우미가 부름)"),
            Map.entry("com/soloproject/backend/support/TestDatabaseGuardTest.java", "이름 규칙만, 접속 없음"),
            Map.entry("com/soloproject/backend/support/TestDatabaseGuardDestructiveTest.java", "모의 연결만"),
            Map.entry("com/soloproject/backend/support/GuardedDatabaseReset.java", "base 테스트가 넘긴 DataSource로만 실행"),
            Map.entry("com/soloproject/backend/support/UnitTestDatabaseForbiddenAutoConfiguration.java",
                    "DataSource 생성을 막는 자동 구성"),
            Map.entry("com/soloproject/backend/support/UnitTestDatabaseForbiddenAutoConfigurationTest.java",
                    "닫힌 포트 주소, 연결 없음"),
            Map.entry("com/soloproject/backend/support/DatabaseTestTaggingTest.java", "이 검사 자체"),
            Map.entry("com/soloproject/backend/global/config/ConfigPrecedenceTest.java",
                    "SpringApplicationBuilder(빈 설정)로 속성 값만 읽음"),
            Map.entry("com/soloproject/backend/outbox/OutboxRelayConfigTest.java",
                    "외부 클래스는 속성 값만 읽고 DB는 @Nested Disabled·Enabled(PostgresIntegrationTest 상속)만"),
            Map.entry("com/soloproject/backend/analysis/anomaly/RealAnalyticsSupport.java", "도우미, @Test 없음"),
            Map.entry("com/soloproject/backend/analysis/forecast/AnalyticsSendProbe.java", "도우미, @Test 없음"),
            Map.entry("com/soloproject/backend/analysis/forecast/P6SqlRecorder.java",
                    "도우미(base 테스트의 DataSource 감쌈), @Test 없음"),
            // 2026-12-08 Flyway 연결 대상 보호: 모두 java.lang.reflect.Proxy 가짜 JDBC·Mockito만 쓰고 드라이버·네트워크 접속 없음
            Map.entry("com/soloproject/backend/global/db/FakeJdbc.java", "가짜 JDBC(Proxy) 도우미, @Test 없음"),
            Map.entry("com/soloproject/backend/global/db/DatabaseTargetPolicyTest.java", "순수 판정, 접속 없음"),
            Map.entry("com/soloproject/backend/global/db/FlywayTargetGuardStrategyTest.java", "모의 Flyway·가짜 JDBC"),
            Map.entry("com/soloproject/backend/global/db/FlywayTargetAfterConnectCallbackTest.java",
                    "실제 Flyway 객체 + 가짜 JDBC DataSource"),
            Map.entry("com/soloproject/backend/global/db/HibernateSchemaActionGuardTest.java", "URL 문자열만, 접속 없음"),
            Map.entry("com/soloproject/backend/global/db/DatabaseGuardContextTest.java",
                    "ApplicationContextRunner + 가짜 JDBC DataSource"),
            // 2026-12-16 PY Y3: 사용자 명시 승인(A안)으로 이 파일 1개만 추가. 실제 DB 미접속은 읽기 전용 확인으로 검토함
            Map.entry("com/soloproject/backend/global/exception/WithdrawnUserForeignKeyResolverY3UnitTest.java",
                    "JdbcTemplate 및 트랜잭션 관리자 모의 객체만 사용하며, 실제 DB 연결과 SQL 실행이 없는 순수 단위 테스트"));

    private static List<Path> sourceFiles() throws IOException {
        try (Stream<Path> files = Files.walk(TEST_SOURCES)) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String binaryName(Path root, Path file) {
        String rel = root.relativize(file).toString().replace('\\', '/');
        return rel.substring(0, rel.length() - ".java".length()).replace('/', '.');
    }

    /** 소스 파일의 최상위 클래스와 모든 중첩 클래스 (초기화하지 않음) */
    private static List<Class<?>> classesOf(Class<?> top) {
        List<Class<?>> all = new ArrayList<>();
        ArrayList<Class<?>> queue = new ArrayList<>(List.of(top));
        while (!queue.isEmpty()) {
            Class<?> c = queue.removeFirst();
            all.add(c);
            queue.addAll(List.of(c.getDeclaredClasses()));
        }
        return all;
    }

    private static List<Class<?>> allTestClasses() throws Exception {
        ClassLoader loader = DatabaseTestTaggingTest.class.getClassLoader();
        List<Class<?>> classes = new ArrayList<>();
        for (Path f : sourceFiles()) {
            classes.addAll(classesOf(Class.forName(binaryName(TEST_SOURCES, f), false, loader)));
        }
        return classes;
    }

    private static boolean hasDbTag(Class<?> c) {
        return AnnotationSupport.findRepeatableAnnotations(c, Tag.class).stream()
                .anyMatch(t -> PostgresIntegrationTest.DB_TAG.equals(t.value()));
    }

    @Test
    void everyPostgresIntegrationTestSubclassIncludingNestedOnesCarriesTheDbTag() throws Exception {
        assertThat(hasDbTag(PostgresIntegrationTest.class)).isTrue();
        Set<String> dbClasses = new TreeSet<>();
        Set<String> missing = new TreeSet<>();
        for (Class<?> c : allTestClasses()) {
            if (PostgresIntegrationTest.class.isAssignableFrom(c) && c != PostgresIntegrationTest.class) {
                dbClasses.add(c.getName());
                if (!hasDbTag(c)) {
                    missing.add(c.getName());
                }
            }
        }
        assertThat(missing).as("db 태그 누락").isEmpty();
        // 대표 경로: HttpApiTest 상속, 다른 파일 안의 @Nested, Flyway 마이그레이션 테스트, 직접 JDBC 테스트, 옵트인 측정
        assertThat(dbClasses).contains(HttpApiTest.class.getName(),
                "com.soloproject.backend.outbox.OutboxRelayConfigTest$Disabled",
                "com.soloproject.backend.outbox.OutboxRelayConfigTest$Enabled",
                "com.soloproject.backend.FlywayMigrationTest",
                "com.soloproject.backend.V5RecoveryMigrationTest",
                "com.soloproject.backend.V6OutboxPendingIndexMigrationTest",
                "com.soloproject.backend.global.db.DeadlockRetryIntegrationTest",
                "com.soloproject.backend.idempotency.IdempotencyExpiryIntegrationTest",
                "com.soloproject.backend.importbatch.ImportStorageAndBatchIntegrationTest",
                "com.soloproject.backend.importbatch.ImportPerformanceMeasurement");
        // 바깥 클래스는 DB를 쓰지 않으므로 태그가 없어 unitTest에서 실행된다
        Class<?> outer = Class.forName("com.soloproject.backend.outbox.OutboxRelayConfigTest", false,
                getClass().getClassLoader());
        assertThat(hasDbTag(outer)).isFalse();
    }

    @Test
    void everySpringBootTestClassGoesThroughPostgresIntegrationTest() throws Exception {
        Set<String> offenders = new TreeSet<>();
        for (Class<?> c : allTestClasses()) {
            if (AnnotatedElementUtils.hasAnnotation(c, SpringBootTest.class)
                    && !PostgresIntegrationTest.class.isAssignableFrom(c)) {
                offenders.add(c.getName());
            }
        }
        assertThat(offenders).as("PostgresIntegrationTest를 거치지 않는 @SpringBootTest").isEmpty();
    }

    @Test
    void testSourcesWithDatabaseAccessCodeAreDbTaggedOrReviewed() throws Exception {
        ClassLoader loader = getClass().getClassLoader();
        Set<String> unreviewed = new TreeSet<>();
        Set<String> staleReview = new TreeSet<>(REVIEWED_NON_DB_FILES.keySet());
        for (Path f : sourceFiles()) {
            String rel = TEST_SOURCES.relativize(f).toString().replace('\\', '/');
            String src = Files.readString(f, StandardCharsets.UTF_8);
            if (!DB_ACCESS.matcher(src).find()) {
                continue;
            }
            Class<?> top = Class.forName(binaryName(TEST_SOURCES, f), false, loader);
            boolean dbTopLevel = PostgresIntegrationTest.class.isAssignableFrom(top) && hasDbTag(top);
            if (dbTopLevel) {
                continue;
            }
            if (REVIEWED_NON_DB_FILES.containsKey(rel)) {
                staleReview.remove(rel);
                continue;
            }
            unreviewed.add(rel);
        }
        assertThat(unreviewed).as("DB 접근 코드가 있지만 db 태그가 없는 테스트 소스(검토 필요)").isEmpty();
        assertThat(staleReview).as("검토 목록에 있지만 더 이상 해당하지 않는 항목").isEmpty();
    }

    /** 실행할 수 있는 DB 테스트 클래스(추상·도우미 제외)가 실제로 있다 — 검사 대상이 비어서 통과하는 일을 막는다 */
    @Test
    void scanFindsConcreteDbTestClasses() throws Exception {
        long concrete = allTestClasses().stream()
                .filter(c -> PostgresIntegrationTest.class.isAssignableFrom(c) && !Modifier.isAbstract(c.getModifiers()))
                .count();
        assertThat(concrete).isGreaterThan(50);
    }
}
