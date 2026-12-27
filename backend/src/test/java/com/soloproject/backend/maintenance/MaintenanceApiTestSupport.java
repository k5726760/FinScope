package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 점검 API 통합 테스트 공통 도우미 (PX X9). 공지 테스트 도우미(X8)와 같은 방식이다: 관리자 준비는 TEST DB에서 그 사용자 한 행의 역할만 바꾸고,
 * 시각은 {@link MutableClock}으로 움직인다(각 테스트 전에 실제 현재 시각으로 되돌린다). 사용자는 점검을 켜기 <b>전에</b> 만든다(회원가입은 차단 대상).
 */
@Import(MutableClock.Config.class)
abstract class MaintenanceApiTestSupport extends HttpApiTest {

    static final String PASSWORD = "Passw0rd!maint";
    static final String SERVICE_MODE = "/api/v1/admin/service-mode";
    static final String WINDOWS = "/api/v1/admin/maintenance-windows";
    static final String STATUS = "/api/v1/service-status";

    @Autowired
    protected MutableClock clock;

    record Account(long id, String email, String jwt) {
    }

    @BeforeEach
    void resetClock() {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    @Override
    protected String signupAndLogin(String email, String password) {
        RateLimiterTestAccess.reset(rateLimiter);
        String jwt = super.signupAndLogin(email, password);
        awaitSignupMailThenClear(email);
        return jwt;
    }

    private void awaitSignupMailThenClear(String email) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (capturedMail.sent().stream().noneMatch(m -> m.to().equals(email))) {
                capturedMail.expect(1);
                if (capturedMail.sent().stream().anyMatch(m -> m.to().equals(email))) {
                    break;
                }
                if (System.nanoTime() >= deadline) {
                    fail("signup mail did not arrive");
                }
                capturedMail.awaitDelivered(1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        capturedMail.clear();
    }

    Account user(String email) {
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    Account unverifiedUser(String email) {
        String jwt = signupAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    Account admin(String email) {
        Account a = user(email);
        assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", a.id())).isOne();
        return a;
    }

    long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    String loginJwt(String email) {
        RateLimiterTestAccess.reset(rateLimiter);
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    String[] auth(Account a, String... extra) {
        String[] h = new String[2 + extra.length];
        h[0] = "Authorization";
        h[1] = bearer(a.jwt());
        System.arraycopy(extra, 0, h, 2, extra.length);
        return h;
    }

    /** 응답과 같은 형식(초가 0이어도 초를 쓴다). {@code OffsetDateTime.toString()}은 0초를 생략한다. */
    static String iso(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, TimeConfig.BUSINESS_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    static String modeBody(Boolean enabled, String message, Instant end) {
        return json("enabled", enabled, "message", message, "expectedEndAt", iso(end));
    }

    static String windowBody(String title, String body, Instant starts, Instant ends) {
        return json("title", title, "body", body, "scheduledStartAt", iso(starts), "scheduledEndAt", iso(ends));
    }

    Res putMode(Account a, String ifMatch, String json) {
        return ifMatch == null ? putJson(SERVICE_MODE, json, auth(a)) : putJson(SERVICE_MODE, json, auth(a, "If-Match", ifMatch));
    }

    /** 웹 관리자 API로 점검 모드를 바꾼다(현재 DB 버전 사용) */
    Res switchMode(Account a, boolean enabled, String message, Instant end) {
        Res r = putMode(a, modeEtag(), modeBody(enabled, message, end));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r;
    }

    /** 테스트 준비: DB 행을 직접 바꾸고(버전 + 1) 이 인스턴스 캐시를 비운다(다음 판정이 DB를 읽는다). 감사 기록 없음 */
    void setModeInDb(boolean enabled, String message, Instant end) {
        assertThat(jdbcTemplate.update("UPDATE service_mode SET enabled = ?, message = ?, expected_end_at = ?, updated_at = now(), "
                + "version = version + 1 WHERE id = 1", enabled, message, end == null ? null : java.sql.Timestamp.from(end))).isOne();
        ServiceModeCacheTestAccess.reset(serviceModeCache);
    }

    /** 테스트 준비: 행을 지워 상태 조회를 실패(UNKNOWN)로 만든다. 다음 테스트 전 공통 초기화가 기본 행을 되돌린다(E4) */
    void makeStatusUnknown() {
        assertThat(jdbcTemplate.update("DELETE FROM service_mode WHERE id = 1")).isOne();
        ServiceModeCacheTestAccess.reset(serviceModeCache);
    }

    long modeVersion() {
        return jdbcTemplate.queryForObject("SELECT version FROM service_mode WHERE id = 1", Long.class);
    }

    String modeEtag() {
        return "\"" + modeVersion() + "\"";
    }

    Map<String, Object> modeRow() {
        return jdbcTemplate.queryForMap("SELECT * FROM service_mode WHERE id = 1");
    }

    long auditCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class);
    }

    List<Map<String, Object>> audits() {
        return jdbcTemplate.queryForList("SELECT id, actor_user_id, action, target_type, target_id, detail::text AS detail "
                + "FROM admin_audit_logs ORDER BY id");
    }

    String role(long userId) {
        return jdbcTemplate.queryForObject("SELECT role FROM users WHERE id = ?", String.class, userId);
    }

    // ------------------------------------------------------------------ 잠금 재현 (독립 트랜잭션)

    /** 별도 연결·트랜잭션에서 sql로 잠금을 쥐고, release 때 afterSql(있으면)을 실행한 뒤 커밋한다 */
    final class Holder {
        private final CountDownLatch locked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Void> done;

        Holder(String sql, Object param, String afterSql, Object afterParam) {
            done = CompletableFuture.runAsync(() -> {
                try (Connection c = dataSource.getConnection()) {
                    TestDatabaseGuard.verifyConnection(c);
                    c.setAutoCommit(false);
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        if (param != null) {
                            ps.setObject(1, param);
                        }
                        if (ps.execute()) {
                            try (ResultSet rs = ps.getResultSet()) {
                                assertThat(rs.next()).isTrue();
                            }
                        }
                    }
                    locked.countDown();
                    assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                    if (afterSql != null) {
                        try (PreparedStatement ps = c.prepareStatement(afterSql)) {
                            ps.setObject(1, afterParam);
                            assertThat(ps.executeUpdate()).isEqualTo(1);
                        }
                    }
                    c.commit();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            try {
                assertThat(locked.await(30, TimeUnit.SECONDS)).as("holder did not take the lock").isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        void release() {
            release.countDown();
            try {
                done.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** 테스트가 실패해도 연결을 놓는다 */
        void abandon() {
            release.countDown();
        }
    }

    Holder hold(String sql, Object param) {
        return new Holder(sql, param, null, null);
    }

    Holder hold(String sql, Object param, String afterSql, Object afterParam) {
        return new Holder(sql, param, afterSql, afterParam);
    }

    private static final String ADVISORY = "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' "
            + "AND ((classid::bigint << 32) | objid::bigint) = ? ";

    long advisoryWaiters(long key, String mode) {
        return jdbcTemplate.queryForObject(ADVISORY + "AND NOT granted AND mode = ?", Long.class, key, mode);
    }

    long advisoryHolders(long key, String mode) {
        return jdbcTemplate.queryForObject(ADVISORY + "AND granted AND mode = ?", Long.class, key, mode);
    }

    void awaitAdvisoryWaiters(long key, String mode, int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (advisoryWaiters(key, mode) < n) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("expected " + n + " waiter(s) on advisory key " + key + " mode " + mode);
            }
            Thread.onSpinWait();
        }
        assertThat(advisoryWaiters(key, mode)).isEqualTo(n);
    }

    /** 행·테이블 잠금(Lock 대기 이벤트)을 기다리는 이 DB의 세션 수가 n 이상이 될 때까지 기다린다 */
    void awaitLockWaiters(int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (lockWaiters() < n) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("expected " + n + " session(s) waiting for a lock");
            }
            Thread.onSpinWait();
        }
    }

    long lockWaiters() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock'", Long.class);
    }
}
