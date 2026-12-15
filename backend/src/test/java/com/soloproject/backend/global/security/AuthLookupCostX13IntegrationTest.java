package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.soloproject.backend.maintenance.ServiceModeCacheTestAccess;
import com.soloproject.backend.support.HttpApiTest;

/**
 * PX X13-A D4: 요청당 사용자 조회 비용 측정 (SPEC §10.1 "요청당 users 1회 조회", AGENTS §5).
 * <ul>
 *   <li>컨텍스트의 {@code dataSource} 빈을 테스트 코드에서만 감싸(P6SqlRecorder와 같은 방식, 운영 의존성 없음) 서버 스레드가 실제로 실행한
 *       SQL을 요청마다 센다. 테스트 스레드(픽스처·HTTP 클라이언트)의 SQL은 세지 않는다.</li>
 *   <li>분류: 인증 조회({@code UserRepository.findAuthState}: users의 id·role·token_version·email_verified_at 단건 SELECT),
 *       그 밖의 users 문장(업무 로직), service_mode 조회(점검 상태 캐시), 나머지.</li>
 *   <li>단정은 <b>횟수만</b> 한다: 인증된 요청은 인증 조회 정확히 1회(요청 안 중복 0), 토큰 없음·형식 오류·만료 토큰·공개 API는 0회.
 *       시간은 기록만 하고(워밍업 뒤 왕복 시간 중앙값·p95·최대) 합격 기준·SLA로 쓰지 않는다.</li>
 *   <li>결과 표는 {@code build/reports/x13-auth-lookup-cost.txt}에 쓴다.</li>
 * </ul>
 */
@Import(AuthLookupCostX13IntegrationTest.SqlCounterConfig.class)
class AuthLookupCostX13IntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!x13cost";
    private static final int WARM_UP = 20;
    private static final int RUNS = 100;
    private static final Path REPORT = Path.of("build", "reports", "x13-auth-lookup-cost.txt");

    // ------------------------------------------------------------------ SQL 계측 (테스트 전용)

    record Sql(String thread, String text) {
    }

    static volatile boolean recording;
    static volatile Thread excluded;
    static final List<Sql> EVENTS = new CopyOnWriteArrayList<>();

    private static void record(String sql) {
        Thread t = Thread.currentThread();
        if (recording && t != excluded) {
            EVENTS.add(new Sql(t.getName(), sql));
        }
    }

    private static Object call(Object target, Method m, Object[] args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static Connection wrap(Connection target) {
        InvocationHandler h = (proxy, m, args) -> {
            Object r = call(target, m, args);
            if (r instanceof PreparedStatement ps && m.getName().equals("prepareStatement")) {
                String sql = (String) args[0];
                return Proxy.newProxyInstance(AuthLookupCostX13IntegrationTest.class.getClassLoader(),
                        new Class<?>[] {PreparedStatement.class}, (p2, m2, a2) -> {
                            if (m2.getName().startsWith("execute") && (a2 == null || a2.length == 0)) {
                                record(sql);
                            }
                            return call(ps, m2, a2);
                        });
            }
            if (r instanceof Statement st && m.getName().equals("createStatement")) {
                return Proxy.newProxyInstance(AuthLookupCostX13IntegrationTest.class.getClassLoader(),
                        new Class<?>[] {Statement.class}, (p2, m2, a2) -> {
                            if (m2.getName().startsWith("execute") && a2 != null && a2.length >= 1 && a2[0] instanceof String s) {
                                record(s);
                            }
                            return call(st, m2, a2);
                        });
            }
            return r;
        };
        return (Connection) Proxy.newProxyInstance(AuthLookupCostX13IntegrationTest.class.getClassLoader(),
                new Class<?>[] {Connection.class}, h);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SqlCounterConfig {
        @Bean
        static BeanPostProcessor x13SqlCounterDataSourceWrapper() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof DataSource ds && "dataSource".equals(name)) {
                        return new DelegatingDataSource(ds) {
                            @Override
                            public Connection getConnection() throws SQLException {
                                return wrap(super.getConnection());
                            }

                            @Override
                            public Connection getConnection(String u, String p) throws SQLException {
                                return wrap(super.getConnection(u, p));
                            }
                        };
                    }
                    return bean;
                }
            };
        }
    }

    private static final Pattern USERS = Pattern.compile("\\busers\\b");

    /**
     * 인증 조회: users에서 정확히 네 열(id·role·token_version·email_verified_at)만 읽는 SELECT, 잠금 없음.
     * 엔티티 전체를 읽는 업무 조회({@code findById}: 모든 열)는 여기에 들지 않는다.
     */
    static boolean isAuthLookup(String sql) {
        String s = sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        int from = s.indexOf(" from ");
        if (!s.startsWith("select ") || from < 0 || s.contains(" for ")) {
            return false;
        }
        String[] cols = s.substring("select ".length(), from).split(",");
        if (cols.length != 4) {
            return false;
        }
        List<String> names = new ArrayList<>();
        for (String c : cols) {
            String col = c.trim();
            names.add(col.substring(col.lastIndexOf('.') + 1));
        }
        return names.containsAll(List.of("id", "role", "token_version", "email_verified_at"))
                && s.substring(from).matches(" from users\\b.*");
    }

    record Counts(int auth, int usersOther, int serviceMode, int other) {
        int total() {
            return auth + usersOther + serviceMode + other;
        }
    }

    static Counts classify(List<Sql> events) {
        int auth = 0;
        int users = 0;
        int mode = 0;
        int other = 0;
        for (Sql e : events) {
            String s = e.text().toLowerCase(Locale.ROOT);
            if (isAuthLookup(e.text())) {
                auth++;
            } else if (s.contains("service_mode")) {
                mode++;
            } else if (USERS.matcher(s).find()) {
                users++;
            } else {
                other++;
            }
        }
        return new Counts(auth, users, mode, other);
    }

    // ------------------------------------------------------------------ 측정

    record Measured(int status, Counts counts, long nanos, List<Sql> sql) {
    }

    private Measured measure(Supplier<Res> request) {
        EVENTS.clear();
        excluded = Thread.currentThread();
        recording = true;
        long t0 = System.nanoTime();
        Res r = request.get();
        long t1 = System.nanoTime();
        recording = false;
        List<Sql> sql = new ArrayList<>(EVENTS);
        return new Measured(r.status(), classify(sql), t1 - t0, sql);
    }

    private final StringBuilder report = new StringBuilder();

    /** 워밍업 뒤 RUNS회: 모든 회차의 상태·인증 조회 횟수를 단정하고, 나머지 횟수·시간은 기록한다 */
    private void condition(String name, int expectedStatus, int expectedAuthLookups, Supplier<Res> request) {
        for (int i = 0; i < WARM_UP; i++) {
            Measured w = measure(request);
            assertThat(w.status()).as(name + " warm-up").isEqualTo(expectedStatus);
        }
        long[] nanos = new long[RUNS];
        int[] minMax = {Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE,
                Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE};
        Measured sample = null;
        for (int i = 0; i < RUNS; i++) {
            Measured m = measure(request);
            assertThat(m.status()).as(name + " run " + i).isEqualTo(expectedStatus);
            assertThat(m.counts().auth()).as(name + " auth lookups in run " + i + " " + m.sql()).isEqualTo(expectedAuthLookups);
            assertThat(m.counts().serviceMode()).as(name + " service_mode lookups in run " + i).isLessThanOrEqualTo(1);
            nanos[i] = m.nanos();
            int[] v = {m.counts().auth(), m.counts().usersOther(), m.counts().serviceMode(), m.counts().total()};
            for (int k = 0; k < 4; k++) {
                minMax[2 * k] = Math.min(minMax[2 * k], v[k]);
                minMax[2 * k + 1] = Math.max(minMax[2 * k + 1], v[k]);
            }
            if (sample == null) {
                sample = m;
            }
        }
        Arrays.sort(nanos);
        double median = nanos[RUNS / 2] / 1e6;
        double p95 = nanos[(int) Math.ceil(RUNS * 0.95) - 1] / 1e6;
        double max = nanos[RUNS - 1] / 1e6;
        report.append(String.format(Locale.ROOT, "%-38s %6d %8s %10s %8s %8s %9.2f %9.2f %9.2f%n", name, expectedStatus,
                range(minMax[0], minMax[1]), range(minMax[2], minMax[3]), range(minMax[4], minMax[5]), range(minMax[6], minMax[7]),
                median, p95, max));
        report.append("    sample SQL threads/statements: ");
        for (Sql s : sample.sql()) {
            String kind = isAuthLookup(s.text()) ? "AUTH" : s.text().toLowerCase(Locale.ROOT).contains("service_mode") ? "MODE"
                    : USERS.matcher(s.text().toLowerCase(Locale.ROOT)).find() ? "USERS" : "OTHER";
            report.append('[').append(kind).append(' ').append(s.thread().replaceAll("\\d+", "N")).append("] ");
        }
        report.append(System.lineSeparator());
    }

    private static String range(int min, int max) {
        return min == max ? Integer.toString(min) : min + "-" + max;
    }

    private static String sign(long userId, long ver, Instant issued, Instant expires) {
        var key = new SecretKeySpec(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject(Long.toString(userId)).issuedAt(issued).expiresAt(expires)
                .claim("ver", ver).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private long idOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    @Test
    void everyAuthenticatedRequestRunsExactlyOneAuthLookupAndUnauthenticatedOrPublicRequestsRunNone() throws IOException {
        String verified = signupVerifiedAndLogin("x13-cost-verified@example.com", PASSWORD);
        String unverified = signupAndLogin("x13-cost-unverified@example.com", PASSWORD);
        String admin = signupVerifiedAndLogin("x13-cost-admin@example.com", PASSWORD);
        assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE email = ?", "x13-cost-admin@example.com")).isOne();
        long verifiedId = idOf("x13-cost-verified@example.com");
        Instant now = Instant.now();
        String verMismatch = sign(verifiedId, 99, now, now.plusSeconds(3600));
        String expired = sign(verifiedId, 0, now.minusSeconds(7200), now.minusSeconds(3600));
        String malformed = "not.a.jwt";

        report.append("X13-A D4 요청당 사용자 조회 비용 (warm-up ").append(WARM_UP).append(", runs ").append(RUNS)
                .append(" per condition, server-thread SQL only, client round-trip time)").append(System.lineSeparator());
        report.append(String.format(Locale.ROOT, "%-38s %6s %8s %10s %8s %8s %9s %9s %9s%n", "condition", "status", "auth",
                "usersOther", "mode", "allSQL", "median_ms", "p95_ms", "max_ms"));

        condition("GET /me (verified)", 200, 1, () -> get("/api/v1/me", "Authorization", bearer(verified)));
        condition("GET /me/transactions (verified)", 200, 1,
                () -> get("/api/v1/me/transactions", "Authorization", bearer(verified)));
        condition("GET /me/transactions (unverified)", 403, 1,
                () -> get("/api/v1/me/transactions", "Authorization", bearer(unverified)));
        condition("GET /admin/ops/summary (admin)", 200, 1,
                () -> get("/api/v1/admin/ops/summary", "Authorization", bearer(admin)));
        condition("GET /admin/ops/summary (user)", 403, 1,
                () -> get("/api/v1/admin/ops/summary", "Authorization", bearer(verified)));
        condition("GET /me (ver mismatch)", 401, 1, () -> get("/api/v1/me", "Authorization", bearer(verMismatch)));
        condition("GET /me (expired JWT)", 401, 0, () -> get("/api/v1/me", "Authorization", bearer(expired)));
        condition("GET /me (malformed JWT)", 401, 0, () -> get("/api/v1/me", "Authorization", bearer(malformed)));
        condition("GET /me (no token)", 401, 0, () -> get("/api/v1/me"));
        condition("GET /notices (public, no token)", 200, 0, () -> get("/api/v1/notices"));
        condition("GET /categories (public, no token)", 200, 0, () -> get("/api/v1/categories"));
        condition("GET /categories (public, with token)", 200, 1,
                () -> get("/api/v1/categories", "Authorization", bearer(verified)));

        // 점검 모드 ON: 상태 행을 직접 바꾸고(버전 + 1) 캐시를 비운다. 인증 조회는 점검 판정 전이므로 1회, 상태 조회는 캐시(3초)로 요청당 0~1회
        assertThat(jdbcTemplate.update("UPDATE service_mode SET enabled = TRUE, updated_at = now(), version = version + 1 "
                + "WHERE id = 1")).isOne();
        ServiceModeCacheTestAccess.reset(serviceModeCache);
        condition("GET /me/transactions (maintenance ON)", 503, 1,
                () -> get("/api/v1/me/transactions", "Authorization", bearer(verified)));
        condition("GET /me (maintenance ON, not blocked)", 200, 1, () -> get("/api/v1/me", "Authorization", bearer(verified)));
        condition("GET /admin/ops/summary (admin, maint ON)", 200, 1,
                () -> get("/api/v1/admin/ops/summary", "Authorization", bearer(admin)));

        report.append("auth = UserRepository.findAuthState 형태의 users 단건 SELECT, usersOther = 업무 로직의 users 문장, ")
                .append("mode = service_mode 조회, allSQL = 서버 스레드 전체 문장 수. 시간은 기록만 하며 합격 기준이 아니다.")
                .append(System.lineSeparator());
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report.toString(), StandardCharsets.UTF_8);
    }
}
