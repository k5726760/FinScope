package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 관리자 API 통합 테스트 공통 도우미 (PX X7). DB 태그 기반({@link HttpApiTest})을 상속한다.
 * <ul>
 *   <li>회원가입은 X5부터 인증 메일 1통을 비동기로 보낸다: 도착을 기다려 캡처를 비운다(다음 테스트로 새지 않게).</li>
 *   <li>로그인 IP 한도(1분 10회)는 이 테스트의 대상이 아니므로 로그인 직전에 메모리 제한기만 비운다(운영 코드·한도 값 불변).</li>
 *   <li>관리자 준비({@link #admin})는 TEST DB에서 그 사용자 한 행의 역할만 바꾼다(token_version 불변이라 기존 토큰 유효). 관리자 API 자체를 거친
 *       변경은 각 테스트가 실제 HTTP로 한다.</li>
 * </ul>
 */
abstract class AdminApiTestSupport extends HttpApiTest {

    static final String PASSWORD = "Passw0rd!admin";

    record Account(long id, String email, String jwt) {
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

    /** 이메일 인증을 마친 일반 사용자 */
    Account user(String email) {
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    /** 이메일 인증을 마치지 않은 일반 사용자 */
    Account unverified(String email) {
        String jwt = signupAndLogin(email, PASSWORD);
        return new Account(userId(email), email, jwt);
    }

    /** 인증된 관리자 (테스트 준비: 한 행의 역할만 ROLE_ADMIN으로, 감사 기록 없음) */
    Account admin(String email) {
        Account a = user(email);
        assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", a.id())).isOne();
        return a;
    }

    String login(String email) {
        RateLimiterTestAccess.reset(rateLimiter);
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    /** 역할 변경에 관련된 사용자 상태 전체 (비교용) */
    Map<String, Object> state(long userId) {
        return jdbcTemplate.queryForMap("SELECT role, token_version, email_verified_at, password_hash, ledger_version, "
                + "analysis_version FROM users WHERE id = ?", userId);
    }

    String role(long userId) {
        return jdbcTemplate.queryForObject("SELECT role FROM users WHERE id = ?", String.class, userId);
    }

    long tokenVersion(long userId) {
        return jdbcTemplate.queryForObject("SELECT token_version FROM users WHERE id = ?", Long.class, userId);
    }

    long auditCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class);
    }

    long adminCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class);
    }

    Res changeRole(Account actor, long targetId, String role, String... extraHeaders) {
        String[] headers = new String[2 + extraHeaders.length];
        headers[0] = "Authorization";
        headers[1] = bearer(actor.jwt());
        System.arraycopy(extraHeaders, 0, headers, 2, extraHeaders.length);
        return putJson("/api/v1/admin/users/" + targetId + "/role", json("role", role), headers);
    }

    boolean tokenWorks(String jwt) {
        return get("/api/v1/me", "Authorization", bearer(jwt)).status() == 200;
    }
}
