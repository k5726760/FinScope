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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PX X5, SPEC §10.8·§10.4, AGENTS §9.5 잠금 대기, 2026-12-11 API 계약): 같은 사용자의 users 행을 다른 트랜잭션이 CSV 적재와
 * 같은 강도({@code FOR NO KEY UPDATE})로 잡고 있는 동안
 * <ul>
 *   <li>재요청은 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}(X4 재설정 요청의 202 흡수 규칙은 적용하지 않음). 새 토큰 없음·
 *       기존 토큰 그대로·메일 없음</li>
 *   <li>확인은 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}. 토큰 미소비·email_verified_at·token_version 그대로</li>
 *   <li>잠금을 잡은 트랜잭션은 영향 없이 커밋되고, 그 뒤 같은 요청은 정상 처리된다. 자동 재시도 없음</li>
 * </ul>
 * 잠금을 잡는 쪽은 주입된 테스트 연결 풀의 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님).
 */
class EmailVerificationLockTimeoutIntegrationTest extends HttpApiTest {

    private static final String REQUEST = "/api/v1/auth/email-verification/request";
    private static final String CONFIRM = "/api/v1/auth/email-verification/confirm";
    private static final String EMAIL = "x5-busy@example.com";
    private static final String PASSWORD = "Passw0rd!x5busy";
    private static final Pattern LINK_TOKEN = Pattern.compile("/email-verification#token=([A-Za-z0-9_-]{43})$", Pattern.MULTILINE);

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @AfterEach
    void releaseLock() {
        releaseHolder.countDown();
    }

    private record Account(long id, String jwt, String raw, long tokenId) {
    }

    private Account signup() {
        assertThat(postJson("/api/v1/auth/signup", signupJson(EMAIL, PASSWORD)).status()).isEqualTo(201);
        AccountMail mail = EmailVerificationSignupIntegrationTest.awaitSignupMailThenClear(capturedMail, EMAIL);
        Res login = postJson("/api/v1/auth/login", signupJson(EMAIL, PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
        Matcher m = LINK_TOKEN.matcher(mail.body());
        assertThat(m.find()).isTrue();
        // 60초 재요청 간격을 실시간으로 기다리지 않도록 회원가입 발급 시각을 2분 앞으로 옮긴다(만료 시각은 그대로 미래)
        jdbcTemplate.update("UPDATE account_tokens SET created_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(120)), mail.tokenId());
        return new Account(id, login.json().get("accessToken").asString(), m.group(1), mail.tokenId());
    }

    private Map<String, Object> userState(long id) {
        return jdbcTemplate.queryForMap(
                "SELECT password_hash, token_version, email_verified_at, ledger_version FROM users WHERE id = ?", id);
    }

    private List<Map<String, Object>> tokens(long id) {
        return jdbcTemplate.queryForList(
                "SELECT id, used_at, revoked_at FROM account_tokens WHERE user_id = ? AND purpose = 'EMAIL_VERIFICATION' ORDER BY id", id);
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
                try (PreparedStatement ps = c.prepareStatement("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?")) {
                    ps.setLong(1, userId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void assertBusy(Res busy, String traceId, String... absent) {
        assertThat(busy.status()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo(traceId);
        assertThat(busy.json().has("errors")).isFalse();
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL");
        for (String s : absent) {
            assertThat(busy.body()).doesNotContain(s);
        }
    }

    @Test
    void aResendWaitingForTheUserLockIs503ResourceBusyAndChangesNothing() throws Exception {
        Account a = signup();
        List<Map<String, Object>> tokensBefore = tokens(a.id());
        Map<String, Object> before = userState(a.id());
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(a.id(), locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        // 메일 미발송 확인 준비(2026-12-11 재검증 수정 A): 회원가입 메일은 도우미가 받고 비웠으므로, 대상 동작 전에 래치를 1로 둔다
        assertThat(capturedMail.sent()).isEmpty();
        capturedMail.expect(1);
        long started = System.nanoTime();
        Res busy = postJson(REQUEST, "", "Authorization", bearer(a.jwt()), "X-Request-Id", "trace-x5-busy-request");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertBusy(busy, "trace-x5-busy-request", a.jwt());
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);              // 잠금 대기 제한 5초, 재시도 없음
        assertThat(tokens(a.id())).isEqualTo(tokensBefore);
        assertThat(userState(a.id())).isEqualTo(before);
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);                                   // 잡고 있던 트랜잭션은 영향 없이 커밋
        assertThat(((Number) userState(a.id()).get("ledger_version")).longValue())
                .isEqualTo(((Number) before.get("ledger_version")).longValue() + 1);

        capturedMail.expect(1);
        assertThat(postJson(REQUEST, "", "Authorization", bearer(a.jwt())).status()).isEqualTo(202);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();
        assertThat(tokens(a.id())).hasSize(2);
    }

    @Test
    void aConfirmWaitingForTheUserLockIs503ResourceBusyAndChangesNothing() throws Exception {
        Account a = signup();
        Map<String, Object> before = userState(a.id());
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(a.id(), locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res busy = postJson(CONFIRM, json("token", a.raw()), "Origin", TEST_CORS_ORIGIN, "X-Request-Id", "trace-x5-busy-confirm");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertBusy(busy, "trace-x5-busy-confirm", a.raw());
        assertThat(busy.header("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);
        assertThat(jdbcTemplate.queryForObject("SELECT used_at FROM account_tokens WHERE id = ?", Timestamp.class, a.tokenId())).isNull();
        assertThat(userState(a.id())).isEqualTo(before);                    // 인증 시각·token_version 그대로
        assertThat(capturedMail.sent()).isEmpty();

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);

        assertThat(postJson(CONFIRM, json("token", a.raw())).status()).isEqualTo(204);
        Map<String, Object> after = userState(a.id());
        assertThat(after.get("email_verified_at")).isNotNull();
        assertThat(after.get("token_version")).isEqualTo(before.get("token_version"));
    }
}
