package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 통합 테스트 (PX X4, SPEC §10.8·§10.4, AGENTS §9.5 잠금 대기): 같은 사용자의 users 행을 다른 트랜잭션이 CSV 적재와 같은 강도
 * ({@code FOR NO KEY UPDATE})로 잡고 있는 동안
 * <ul>
 *   <li>재설정 <b>요청</b>은 약 5초 뒤 전체 롤백되고 평소와 같은 {@code 202}·같은 본문·{@code Retry-After} 없음(2026-12-10 사용자 확정). 새 토큰
 *       없음·기존 토큰 그대로·메일 없음·민감정보 없는 WARN 1건. 자동 재시도 없음</li>
 *   <li>재설정 <b>확인</b>은 기존 계약대로 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}. 토큰 미소비·해시·token_version·
 *       email_verified_at 그대로·메일 없음</li>
 *   <li>잠금을 잡은 트랜잭션은 영향 없이 커밋되고, 그 뒤 같은 요청은 정상 처리된다</li>
 * </ul>
 * 잠금을 잡는 쪽은 주입된 테스트 연결 풀의 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님). 없는 계정의 요청은 잠금을 기다리지 않아
 * 응답 시간이 다르다(SPEC §10.4의 기존 한계, 이 테스트는 그 차이를 기록만 한다).
 */
class PasswordResetLockTimeoutIntegrationTest extends HttpApiTest {

    private static final String REQUEST = "/api/v1/auth/password-reset/request";
    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String EMAIL = "x4-busy@example.com";
    private static final String OLD = "Passw0rd!x4busy";
    private static final String NEW = "N3w-Passw0rd!busy";
    private static final String ACCEPTED_MESSAGE = "입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.";

    private final CountDownLatch releaseHolder = new CountDownLatch(1);
    private Logger serviceLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        serviceLogger = (Logger) LoggerFactory.getLogger(PasswordResetService.class);
        logs = new ListAppender<>();
        logs.start();
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLockAndLogs() {
        releaseHolder.countDown();
        serviceLogger.detachAppender(logs);
    }

    private long userId() {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
    }

    private Map<String, Object> userState(long id) {
        return jdbcTemplate.queryForMap(
                "SELECT password_hash, token_version, email_verified_at, ledger_version FROM users WHERE id = ?", id);
    }

    /** 사용자의 재설정 토큰 (X5: 회원가입의 이메일 인증 토큰과 섞이지 않게 목적을 명시한다) */
    private List<Map<String, Object>> tokens(long id) {
        return jdbcTemplate.queryForList(
                "SELECT id, used_at, revoked_at FROM account_tokens WHERE user_id = ? AND purpose = 'PASSWORD_RESET' ORDER BY id", id);
    }

    /**
     * 기반 도우미 + X5 회원가입 인증 메일 격리: X5부터 회원가입은 이메일 인증 메일 1통을 보낸다. 그 메일이 도착할 때까지 기다려 확인하고 캡처를
     * 비우므로, 이 클래스의 메일 건수 검증은 재설정 관련 메일만 센다({@link EmailVerificationSignupIntegrationTest#awaitSignupMailThenClear}).
     */
    @Override
    protected String signupAndLogin(String email, String password) {
        String jwt = super.signupAndLogin(email, password);
        EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, email);
        return jwt;
    }

    private long activeToken(long userId, String raw) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at)
                VALUES (?, 'PASSWORD_RESET', ?, ?, ?) RETURNING id
                """, Long.class, userId, AccountTokenCodec.hash(raw), Timestamp.from(now.minusSeconds(60)),
                Timestamp.from(now.plus(10, ChronoUnit.MINUTES)));
    }

    /** 별도 연결에서 users 행을 FOR NO KEY UPDATE로 잡고, 놓기 직전에 적재처럼 ledger_version을 올린 뒤 커밋한다 */
    private CompletableFuture<Void> holdUserRow(long userId, CountDownLatch locked) {
        return CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                    ps.setLong(1, userId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                    }
                }
                locked.countDown();
                assertThat(releaseHolder.await(60, TimeUnit.SECONDS)).isTrue();
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?")) {
                    ps.setLong(1, userId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void aRequestWaitingForTheUserLockRollsBackAndStillReturnsTheSame202() throws Exception {
        signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = new AccountTokenCodec().newRawToken();
        long existing = activeToken(id, raw);
        List<Map<String, Object>> tokensBefore = tokens(id);
        Map<String, Object> before = userState(id);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(id, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long unknownStarted = System.nanoTime();
        Res unknown = postJson(REQUEST, json("email", "x4-busy-nobody@example.com"));
        long unknownMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - unknownStarted);

        long started = System.nanoTime();
        Res busy = postJson(REQUEST, json("email", EMAIL), "X-Request-Id", "trace-x4-busy-request");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).isEqualTo(202);
        assertThat(busy.json().get("message").asString()).isEqualTo(ACCEPTED_MESSAGE);
        assertThat(busy.body()).isEqualTo(unknown.body());                   // 같은 본문
        assertThat(busy.header("Retry-After")).isNull();
        assertThat(busy.body()).doesNotContain("RESOURCE_BUSY", "55P03", "lock_timeout");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);              // 잠금 대기 제한 5초, 재시도 없음
        assertThat(unknownMillis).isLessThan(4_500L);                       // 없는 계정은 잠금을 기다리지 않는다(기존 한계)
        assertThat(tokens(id)).isEqualTo(tokensBefore);                     // 새 토큰 없음·기존 토큰 그대로
        assertThat(userState(id)).isEqualTo(before);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(logs.list).hasSize(1);
        assertThat(logs.list.getFirst().getFormattedMessage()).isEqualTo("password reset request not issued reason=LOCK_TIMEOUT");
        assertThat(logs.list.getFirst().getThrowableProxy()).isNull();

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);                                   // 잡고 있던 트랜잭션은 영향 없이 커밋
        assertThat(((Number) userState(id).get("ledger_version")).longValue())
                .isEqualTo(((Number) before.get("ledger_version")).longValue() + 1);

        capturedMail.expect(1);
        assertThat(postJson(REQUEST, json("email", EMAIL)).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        assertThat(tokens(id)).hasSize(2);
        assertThat(jdbcTemplate.queryForObject("SELECT revoked_at FROM account_tokens WHERE id = ?", Timestamp.class, existing))
                .isNotNull();                                                // 이번에는 재발급으로 폐기
    }

    @Test
    void aConfirmWaitingForTheUserLockIs503ResourceBusyAndChangesNothing() throws Exception {
        String jwt = signupAndLogin(EMAIL, OLD);
        long id = userId();
        String raw = new AccountTokenCodec().newRawToken();
        long tokenId = activeToken(id, raw);
        Map<String, Object> before = userState(id);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(id, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = postJson(CONFIRM, json("token", raw, "newPassword", NEW), "Origin", TEST_CORS_ORIGIN,
                "X-Request-Id", "trace-x4-busy-confirm");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(busy.status()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo("trace-x4-busy-confirm");
        assertThat(busy.json().has("errors")).isFalse();
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.header("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", "users", raw, NEW);
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);
        assertThat(jdbcTemplate.queryForObject("SELECT used_at FROM account_tokens WHERE id = ?", Timestamp.class, tokenId)).isNull();
        assertThat(userState(id)).isEqualTo(before);                        // 해시·버전·인증 시각 그대로
        assertThat(get("/api/v1/me", "Authorization", bearer(jwt)).status()).isEqualTo(200);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(logs.list).isEmpty();                                    // 확인의 503은 흡수하지 않는다

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);

        capturedMail.expect(1);
        assertThat(postJson(CONFIRM, json("token", raw, "newPassword", NEW)).status()).isEqualTo(204);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(capturedMail.sent()).hasSize(1);
        assertThat(((Number) userState(id).get("token_version")).longValue()).isEqualTo(1L);
    }
}
