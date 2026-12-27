package com.soloproject.backend.notice;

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
 * 공지 API 통합 테스트 공통 도우미 (PX X8). DB 태그 기반({@link HttpApiTest})을 상속하고, 노출 경계를 재현하려고 시각을 직접 움직이는
 * {@link MutableClock}을 쓴다(각 테스트 전에 실제 현재 시각으로 되돌린다).
 * <ul>
 *   <li>회원가입 인증 메일 도착을 기다려 캡처를 비우고, 로그인 직전에 메모리 요청 제한기만 비운다(X7 AdminApiTestSupport와 같은 방식).</li>
 *   <li>관리자 준비({@link #admin})는 TEST DB에서 그 사용자 한 행의 역할만 바꾼다(감사 기록 없음, 기존 토큰 유효).</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
abstract class NoticeApiTestSupport extends HttpApiTest {

    static final String PASSWORD = "Passw0rd!notice";
    static final String ADMIN_NOTICES = "/api/v1/admin/notices";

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

    Account admin(String email) {
        Account a = user(email);
        assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", a.id())).isOne();
        return a;
    }

    long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    String[] auth(Account a, String... extra) {
        String[] h = new String[2 + extra.length];
        h[0] = "Authorization";
        h[1] = bearer(a.jwt());
        System.arraycopy(extra, 0, h, 2, extra.length);
        return h;
    }

    static String body(String title, String body, Boolean pinned, Instant starts, Instant ends) {
        return json("title", title, "body", body, "pinned", pinned, "publishStartsAt", iso(starts), "publishEndsAt", iso(ends));
    }

    /** 응답과 같은 형식(초가 0이어도 초를 쓴다). {@code OffsetDateTime.toString()}은 0초를 생략한다. */
    static String iso(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, TimeConfig.BUSINESS_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    Res create(Account a, String json) {
        return postJson(ADMIN_NOTICES, json, auth(a));
    }

    /** 생성 → id. 상태 201 확인 */
    long createId(Account a, String title, boolean pinned, Instant starts, Instant ends) {
        Res r = create(a, body(title, "본문 " + title, pinned, starts, ends));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    Res put(Account a, long id, String ifMatch, String json) {
        return ifMatch == null ? putJson(ADMIN_NOTICES + "/" + id, json, auth(a))
                : putJson(ADMIN_NOTICES + "/" + id, json, auth(a, "If-Match", ifMatch));
    }

    Res publish(Account a, long id, String ifMatch) {
        return ifMatch == null ? postJson(ADMIN_NOTICES + "/" + id + "/publish", "", auth(a))
                : postJson(ADMIN_NOTICES + "/" + id + "/publish", "", auth(a, "If-Match", ifMatch));
    }

    Res unpublish(Account a, long id, String ifMatch) {
        return ifMatch == null ? postJson(ADMIN_NOTICES + "/" + id + "/unpublish", "", auth(a))
                : postJson(ADMIN_NOTICES + "/" + id + "/unpublish", "", auth(a, "If-Match", ifMatch));
    }

    Res remove(Account a, long id, String ifMatch) {
        return ifMatch == null ? delete(ADMIN_NOTICES + "/" + id, auth(a)) : delete(ADMIN_NOTICES + "/" + id, auth(a, "If-Match", ifMatch));
    }

    /** 현재 DB 버전으로 게시하고 새 ETag를 돌려준다 */
    String publishNow(Account a, long id) {
        Res r = publish(a, id, etagOf(id));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.header("ETag");
    }

    String etagOf(long id) {
        return "\"" + version(id) + "\"";
    }

    long version(long id) {
        return jdbcTemplate.queryForObject("SELECT version FROM notices WHERE id = ?", Long.class, id);
    }

    Map<String, Object> row(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM notices WHERE id = ?", id);
    }

    long noticeCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM notices", Long.class);
    }

    long publishedPinnedCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notices WHERE status = 'PUBLISHED' AND pinned AND deleted_at IS NULL", Long.class);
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

    // ================================================================== 잠금 경쟁 도우미 (실제 별도 연결·트랜잭션, sleep으로 순서를 맞추지 않음)

    /** 별도 연결에서 잡고 있는 트랜잭션. {@link #release()}하면 afterSql(있으면)을 실행하고 커밋한다 */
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
                        ps.setObject(1, param);
                        try (ResultSet rs = ps.executeQuery()) {
                            assertThat(rs.next()).isTrue();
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

    /** advisory 잠금 key를 mode(ShareLock·ExclusiveLock)로 기다리는(granted = false) 세션 수 */
    long advisoryWaiters(long key, String mode) {
        return jdbcTemplate.queryForObject(ADVISORY + "AND NOT granted AND mode = ?", Long.class, key, mode);
    }

    /** advisory 잠금 key를 mode로 쥔 세션 수 */
    long advisoryHolders(long key, String mode) {
        return jdbcTemplate.queryForObject(ADVISORY + "AND granted AND mode = ?", Long.class, key, mode);
    }

    /** DB에서 기다리는 세션이 n개가 될 때까지 확인한다 (최대 4초: 역할 변경 lock_timeout 5초 안) */
    void awaitWaiters(long key, String mode, int n) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (advisoryWaiters(key, mode) < n) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("expected " + n + " waiter(s) on advisory key " + key + " mode " + mode);
            }
            Thread.onSpinWait();
        }
        assertThat(advisoryWaiters(key, mode)).isEqualTo(n);
    }
}
