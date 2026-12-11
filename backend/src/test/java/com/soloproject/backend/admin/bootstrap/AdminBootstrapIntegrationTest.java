package com.soloproject.backend.admin.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.DatabaseGuardMode;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

import tools.jackson.databind.json.JsonMapper;

/**
 * 통합 테스트 (PX X7, SPEC §10.5 D6·D7·Q7, AGENTS §9.5 관리자 최초 지정): 최초 관리자 지정 명령 본체를 <b>TEST DB에서만</b> 실행해 계약을 확인한다
 * (실제 Gradle 명령·개발·수동 DB는 쓰지 않는다). 명령은 테스트 연결 풀을 받아 자기 트랜잭션으로 실행한다.
 */
class AdminBootstrapIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!boot";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void release() {
        releaseHolder.countDown();
    }

    private record Run(int exit, String output) {
    }

    private Run run(Clock clock, String... argv) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        AdminBootstrapCommand command = new AdminBootstrapCommand(dataSource, clock,
                new PrintStream(buf, true, StandardCharsets.UTF_8), MAPPER);
        int exit = command.run(AdminBootstrapCommand.parse(argv, EnumSet.of(DatabaseGuardMode.TEST)));
        return new Run(exit, buf.toString(StandardCharsets.UTF_8));
    }

    private Run preview(long userId) {
        return run(Clock.systemUTC(), "--mode=TEST", "--target=soloproject_test:" + userId);
    }

    private Run confirm(long userId) {
        return confirm(Clock.systemUTC(), userId);
    }

    private Run confirm(Clock clock, long userId) {
        String t = "soloproject_test:" + userId;
        return run(clock, "--mode=TEST", "--target=" + t, "--confirm=" + t);
    }

    @Override
    protected String signupAndLogin(String email, String password) {
        RateLimiterTestAccess.reset(rateLimiter);
        String jwt = super.signupAndLogin(email, password);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);   // X5: 회원가입 인증 메일(비동기)을 기다려 비운다
        try {
            while (capturedMail.sent().stream().noneMatch(m -> m.to().equals(email)) && System.nanoTime() < deadline) {
                capturedMail.expect(1);
                if (capturedMail.sent().stream().noneMatch(m -> m.to().equals(email))) {
                    capturedMail.awaitDelivered(1);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        capturedMail.clear();
        return jwt;
    }

    private long verifiedUser(String email) {
        signupVerifiedAndLogin(email, PASSWORD);
        return userId(email);
    }

    private long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private Map<String, Object> state(long id) {
        return jdbcTemplate.queryForMap("SELECT role, token_version, email_verified_at, password_hash, ledger_version FROM users "
                + "WHERE id = ?", id);
    }

    private long audits() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class);
    }

    private long admins() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class);
    }

    @Test
    void previewShowsMaskedTargetAndChangesNothing() {
        String email = "bootstrap-dev@example.com";
        long id = verifiedUser(email);
        Map<String, Object> before = state(id);

        Run r = preview(id);
        assertThat(r.exit()).isZero();
        assertThat(r.output()).contains("userId=" + id, "email=b***@e***", "emailVerified=true", "createdAt=", "+09:00",
                "confirm=no (preview only)", "result=WOULD_PROMOTE", "아무것도 바꾸지 않았습니다");
        assertThat(r.output()).doesNotContain(email, "example.com", PASSWORD, (String) before.get("password_hash"));
        assertThat(state(id)).isEqualTo(before);
        assertThat(audits()).isZero();
    }

    @Test
    void previewReportsTheOutcomeConfirmWouldHave() {
        long unverified;
        signupAndLogin("bootstrap-unverified@example.com", PASSWORD);
        unverified = userId("bootstrap-unverified@example.com");
        assertThat(preview(unverified).exit()).isEqualTo(6);
        assertThat(preview(unverified + 10_000).exit()).isEqualTo(5);
        long a = verifiedUser("bootstrap-a@example.com");
        long b = verifiedUser("bootstrap-b@example.com");
        jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", a);
        assertThat(preview(b).exit()).isEqualTo(7);
        assertThat(preview(a).output()).contains("result=ALREADY_SOLE_ADMIN");
        assertThat(audits()).isZero();
        assertThat(admins()).isOne();
    }

    @Test
    void confirmPromotesAtomicallyWithAuditAndInvalidatesOldTokens() {
        String email = "bootstrap-dev@example.com";
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        long id = userId(email);
        Map<String, Object> before = state(id);
        Instant at = Instant.parse("2026-12-11T03:00:00.123456Z");

        Run r = confirm(Clock.fixed(at, ZoneId.of("Asia/Seoul")), id);
        assertThat(r.exit()).isZero();
        assertThat(r.output()).contains("result=PROMOTED").doesNotContain(email, PASSWORD);
        Map<String, Object> after = state(id);
        assertThat(after.get("role")).isEqualTo("ROLE_ADMIN");
        assertThat(((Number) after.get("token_version")).longValue()).isEqualTo(((Number) before.get("token_version")).longValue() + 1);
        assertThat(after.get("password_hash")).isEqualTo(before.get("password_hash"));
        assertThat(after.get("ledger_version")).isEqualTo(before.get("ledger_version"));

        Map<String, Object> audit = jdbcTemplate.queryForMap("SELECT actor_user_id, action, target_type, target_id, detail::text AS d, "
                + "created_at FROM admin_audit_logs");
        assertThat(audit.get("actor_user_id")).isNull();
        assertThat(audit.get("action")).isEqualTo("BOOTSTRAP_PROMOTE");
        assertThat(audit.get("target_type")).isEqualTo("USER");
        assertThat(((Number) audit.get("target_id")).longValue()).isEqualTo(id);
        assertThat(((java.sql.Timestamp) audit.get("created_at")).toInstant()).isEqualTo(at);   // 앱 Clock
        var detail = MAPPER.readTree((String) audit.get("d"));
        assertThat(detail.properties()).hasSize(3);
        assertThat(detail.get("fromRole").asString()).isEqualTo("ROLE_USER");
        assertThat(detail.get("toRole").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(detail.get("source").asString()).isEqualTo("BOOTSTRAP_COMMAND");
        assertThat(detail.has("requestId")).isFalse();
        assertThat((String) audit.get("d")).doesNotContain(email, PASSWORD, jwt);

        assertThat(get("/api/v1/me", "Authorization", bearer(jwt)).status()).isEqualTo(401);   // 기존 토큰 무효
        RateLimiterTestAccess.reset(rateLimiter);
        String fresh = postJson("/api/v1/auth/login", signupJson(email, PASSWORD)).json().get("accessToken").asString();
        Res list = get("/api/v1/admin/admins", "Authorization", bearer(fresh));
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.json().get("items").get(0).get("grantedAt").asString()).isEqualTo("2026-12-11T12:00:00+09:00");
    }

    @Test
    void alreadySoleAdminIsNoOpAndOtherAdminOrUnverifiedIsRejected() {
        long a = verifiedUser("bootstrap-a@example.com");
        assertThat(confirm(a).exit()).isZero();
        Map<String, Object> promoted = state(a);
        Run again = confirm(a);
        assertThat(again.exit()).isZero();
        assertThat(again.output()).contains("result=ALREADY_SOLE_ADMIN");
        assertThat(state(a)).isEqualTo(promoted);   // token_version 그대로
        assertThat(audits()).isOne();

        long b = verifiedUser("bootstrap-b@example.com");
        Map<String, Object> bBefore = state(b);
        Run other = confirm(b);
        assertThat(other.exit()).isEqualTo(7);
        assertThat(other.output()).contains("result=OTHER_ADMIN");
        assertThat(state(b)).isEqualTo(bBefore);
        assertThat(audits()).isOne();

        jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id = ?", a);   // 관리자 0명으로 되돌림(테스트 준비)
        signupAndLogin("bootstrap-unverified@example.com", PASSWORD);
        long u = userId("bootstrap-unverified@example.com");
        Map<String, Object> uBefore = state(u);
        assertThat(confirm(u).exit()).isEqualTo(6);
        assertThat(state(u)).isEqualTo(uBefore);
        assertThat(confirm(u + 10_000).exit()).isEqualTo(5);
        assertThat(audits()).isOne();
        assertThat(admins()).isZero();
    }

    @Test
    void wrongModeForTheConnectedDatabaseIsRejectedBeforeAnyChange() {
        long id = verifiedUser("bootstrap-dev@example.com");
        Map<String, Object> before = state(id);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        AdminBootstrapCommand command = new AdminBootstrapCommand(dataSource, Clock.systemUTC(),
                new PrintStream(buf, true, StandardCharsets.UTF_8), MAPPER);
        String t = "soloproject_manual:" + id;   // MANUAL 모드 인수로 TEST DB 연결을 넘긴다: 실제 연결 대상 검사에서 거부
        int exit = command.run(AdminBootstrapCommand.parse(new String[] {"--mode=MANUAL", "--target=" + t, "--confirm=" + t},
                EnumSet.of(DatabaseGuardMode.MANUAL)));
        assertThat(exit).isEqualTo(3);
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("DB 연결 대상 확인 실패");
        assertThat(state(id)).isEqualTo(before);
        assertThat(audits()).isZero();
    }

    @Test
    void failureAfterTheRoleUpdateRollsBackEverything() {
        long id = verifiedUser("bootstrap-dev@example.com");
        Map<String, Object> before = state(id);
        Clock broken = new Clock() {   // 역할 UPDATE 뒤 감사 시각을 얻을 때 실패
            @Override public ZoneId getZone() { return ZoneId.of("Asia/Seoul"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { throw new IllegalStateException("simulated clock failure"); }
        };
        Run r = confirm(broken, id);
        assertThat(r.exit()).isOne();
        assertThat(r.output()).contains("IllegalStateException").doesNotContain("simulated");
        assertThat(state(id)).isEqualTo(before);
        assertThat(audits()).isZero();
        assertThat(admins()).isZero();
    }

    @Test
    void concurrentBootstrapsOfDifferentTargetsPromoteExactlyOne() {
        for (int round = 0; round < 5; round++) {
            long a = verifiedUser("bootstrap-ca" + round + "@example.com");
            long b = verifiedUser("bootstrap-cb" + round + "@example.com");
            List<Integer> exits = concurrently(2, i -> confirm(i == 0 ? a : b).exit());
            assertThat(exits).as("round %d", round).containsExactlyInAnyOrder(0, 7);
            assertThat(admins()).isOne();
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE target_id IN (?, ?)", Long.class, a, b))
                    .isOne();
            jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id IN (?, ?)", a, b);   // 다음 라운드 준비
        }
    }

    @Test
    void lockedTargetGivesBusyExitAndChangesNothing() throws Exception {
        long id = verifiedUser("bootstrap-dev@example.com");
        Map<String, Object> before = state(id);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                    ps.setLong(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                    }
                }
                locked.countDown();
                assertThat(releaseHolder.await(60, TimeUnit.SECONDS)).isTrue();
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        Run r = confirm(id);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(r.exit()).isEqualTo(8);
        assertThat(elapsed).isBetween(4_500L, 30_000L);
        assertThat(state(id)).isEqualTo(before);
        assertThat(audits()).isZero();
        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);
        assertThat(confirm(id).exit()).isZero();   // 자동 재시도 없음: 다시 실행해야 반영
    }
}
