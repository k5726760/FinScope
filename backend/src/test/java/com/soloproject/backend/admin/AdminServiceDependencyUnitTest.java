package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * 단위 테스트 (PX X7, SPEC §10.5 S3·D15, AGENTS §5): 관리자 패키지는 거래·프로필·스냅샷·알림 등 금융 데이터 리포지토리·서비스에 의존하지 않고,
 * 금융 데이터 테이블을 SQL로 읽지 않는다. 관리자 패키지의 모든 클래스(소스 파일 기준)의 생성자 인수·필드 타입과 소스의 테이블 이름을 검사한다.
 */
class AdminServiceDependencyUnitTest {

    private static final Path ADMIN_SOURCES = Path.of("src", "main", "java", "com", "soloproject", "backend", "admin");
    private static final List<String> FINANCIAL_PACKAGES = List.of("transaction", "profile", "analysis", "alert", "forecast",
            "runway", "ledger", "income", "ingestion", "importbatch", "analytics", "recovery", "idempotency")
            .stream().map(p -> "com.soloproject.backend." + p + ".").toList();
    private static final List<String> FINANCIAL_TABLES = List.of("transactions", "financial_profiles",
            "monthly_pattern_snapshots", "alerts", "idempotency_keys", "processed_events", "outbox_recoveries");

    private static List<Path> sources() throws IOException {
        try (Stream<Path> s = Files.walk(ADMIN_SOURCES)) {
            return s.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static List<Class<?>> classes() throws Exception {
        List<Class<?>> result = new java.util.ArrayList<>();
        for (Path p : sources()) {
            String rel = ADMIN_SOURCES.relativize(p).toString().replace('\\', '/').replace(".java", "").replace('/', '.');
            Class<?> c = Class.forName("com.soloproject.backend.admin." + rel);
            result.add(c);
            result.addAll(List.of(c.getDeclaredClasses()));
        }
        return result;
    }

    @Test
    void scanFindsAdminClasses() throws Exception {
        assertThat(classes()).extracting(Class::getSimpleName)
                .contains("AdminController", "AdminRoleService", "AdminRoleWriter", "AdminQueryService", "AdminBootstrapCommand");
    }

    @Test
    void noAdminClassDependsOnFinancialRepositoriesOrServices() throws Exception {
        Set<String> offenders = new TreeSet<>();
        for (Class<?> c : classes()) {
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                for (Class<?> t : k.getParameterTypes()) {
                    check(c, t, offenders);
                }
            }
            for (Field f : c.getDeclaredFields()) {
                check(c, f.getType(), offenders);
            }
        }
        assertThat(offenders).isEmpty();
    }

    private static void check(Class<?> owner, Class<?> type, Set<String> offenders) {
        String name = type.getName();
        if (FINANCIAL_PACKAGES.stream().anyMatch(name::startsWith)) {
            offenders.add(owner.getName() + " -> " + name);
        }
        if (name.endsWith("Repository") && !name.startsWith("com.soloproject.backend.admin.")) {
            offenders.add(owner.getName() + " -> " + name);
        }
    }

    @Test
    void adminSqlDoesNotReadFinancialTables() throws Exception {
        Set<String> offenders = new TreeSet<>();
        for (Path p : sources()) {
            String src = Files.readString(p, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (String table : FINANCIAL_TABLES) {
                if (src.matches("(?s).*\\b(from|join|into|update)\\s+" + table + "\\b.*")) {
                    offenders.add(p.getFileName() + " -> " + table);
                }
            }
            assertThat(src).as(p.getFileName().toString()).doesNotContain("import com.soloproject.backend.transaction.",
                    "import com.soloproject.backend.profile.", "import com.soloproject.backend.alert.",
                    "import com.soloproject.backend.analysis.");
        }
        assertThat(offenders).isEmpty();
    }
}
