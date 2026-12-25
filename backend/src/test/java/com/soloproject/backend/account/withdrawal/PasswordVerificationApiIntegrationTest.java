package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.account.profile.image.ProfileImageTestAccess;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.MutableClock;

/**
 * 통합 테스트 (2026-12-24, API §10.6, SPEC §11.4·§10.3): {@code POST /api/v1/me/password-verification}. TEST DB만 쓴다.
 * <ul>
 *   <li>계약: 일치 204·본문 없음, 불일치·입력 오류 400, 인증 실패 401, 미인증 사용자 허용, 다른 메서드·사용자 지정 불가</li>
 *   <li>부수 효과 없음: 모든 표의 내용과 사진 파일이 호출 전후로 같고, 기존 토큰이 계속 유효하며, 로그에 비밀번호가 없다</li>
 *   <li>한도: 비밀번호 변경·회원 탈퇴와 불일치 5회 공유, 전체 시도 10회, 동시 요청, 사용자 격리, 창 경계, 로그인 한도와 분리</li>
 *   <li>확인 성공이 최종 검증을 대신하지 않음: 그 뒤 비밀번호가 바뀌거나 세션이 끝나면 탈퇴 401, 비밀번호가 틀리면 400, 마지막 관리자는 409</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
@ExtendWith(OutputCaptureExtension.class)
class PasswordVerificationApiIntegrationTest extends WithdrawalTestSupport {

    private static final String VERIFY = "/api/v1/me/password-verification";
    private static final String NEW = "N3w-Passw0rd!pv";
    private static final Instant WINDOW = Instant.parse("2026-12-24T06:00:00Z");

    @Autowired private MutableClock clock;

    @BeforeEach
    void alignClock() {
        clock.set(WINDOW);
    }

    private Res check(Account a, String password) {
        return postJson(VERIFY, json("currentPassword", password), auth(a));
    }

    private Res change(Account a, String current) {
        return putJson("/api/v1/me/password", json("currentPassword", current, "newPassword", NEW), auth(a));
    }

    private int count(RateLimitPolicy policy, Account a) {
        return RateLimiterTestAccess.currentCount(rateLimiter, policy, String.valueOf(a.id()));
    }

    private int mismatches(Account a) {
        return count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, a);
    }

    private int attempts(Account a) {
        return count(RateLimitPolicy.PASSWORD_VERIFICATION_USER, a);
    }

    private static void assertError(Res res, int status, String code) {
        assertThat(res.status()).as(res.body()).isEqualTo(status);
        assertThat(res.json().get("code").asString()).isEqualTo(code);
    }

    private static void assertMismatch(Res res) {
        assertError(res, 400, "CURRENT_PASSWORD_MISMATCH");
        assertThat(res.json().get("message").asString()).isEqualTo("현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.");
    }

    private static void assertTooMany(Res res, String retryAfter) {
        assertError(res, 429, "TOO_MANY_REQUESTS");
        assertThat(res.header("Retry-After")).isEqualTo(retryAfter);
    }

    /** public 스키마의 모든 표 내용(이력 표 포함) */
    private Map<String, String> wholeDatabase() {
        Map<String, String> m = new TreeMap<>();
        for (String t : jdbcTemplate.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' "
                + "AND table_type = 'BASE TABLE'", String.class)) {
            m.put(t, tableDigest(t));
        }
        assertThat(m).containsKeys("users", "admin_audit_logs", "outbox_events", "account_tokens", "idempotency_keys");
        return m;
    }

    private List<String> photoFiles() throws Exception {
        Path root = ProfileImageTestAccess.root(profileImageStorage);
        try (Stream<Path> s = Files.list(root)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // ------------------------------------------------------------------ 계약

    @Test
    void matchAndMismatchChangeNothingInTheDatabaseFilesOrSessions(CapturedOutput output) throws Exception {
        Account a = verified("pv-a@example.com");
        Account b = verified("pv-b@example.com");
        seed(a);
        seed(b);
        Map<String, String> before = wholeDatabase();
        List<String> files = photoFiles();

        Res ok = check(a, PASSWORD);
        assertThat(ok.status()).as(ok.body()).isEqualTo(204);
        assertThat(ok.body()).isEmpty();
        assertMismatch(check(a, WRONG));
        assertError(postJson(VERIFY, "{}", auth(a)), 400, "INVALID_REQUEST");
        assertError(postJson(VERIFY, json("currentPassword", null), auth(a)), 400, "INVALID_REQUEST");
        assertError(postJson(VERIFY, "{", auth(a)), 400, "INVALID_REQUEST");

        assertThat(wholeDatabase()).isEqualTo(before);
        assertThat(photoFiles()).isEqualTo(files);
        assertThat(get("/api/v1/me", auth(a)).status()).isEqualTo(200);   // 토큰·세션 그대로
        assertThat(get("/api/v1/me", auth(b)).status()).isEqualTo(200);
        assertThat(output.getAll()).doesNotContain(PASSWORD).doesNotContain(WRONG);
    }

    @Test
    void unknownFieldsAreRejectedAndTheTargetIsAlwaysTheCaller() {
        Account a = verified("pv-strict@example.com");
        Account b = verified("pv-target@example.com");
        Res extra = postJson(VERIFY, json("currentPassword", PASSWORD, "userId", b.id()), auth(a));
        assertError(extra, 400, "INVALID_REQUEST");
        assertThat(extra.json().get("errors").get(0).get("field").asString()).isEqualTo("userId");
        assertThat(attempts(a)).isZero();   // 형식 오류는 세지 않는다
        assertThat(check(a, PASSWORD).status()).isEqualTo(204);
        assertThat(attempts(b)).isZero();
        assertThat(postJson(VERIFY + "?userId=" + b.id(), json("currentPassword", WRONG), auth(a)).status()).isEqualTo(400);
        assertThat(List.of(mismatches(a), mismatches(b))).containsExactly(1, 0);
    }

    @Test
    void anUnverifiedUserCanVerifyAndInvalidTokensAre401() {
        Account u = unverified("pv-unverified@example.com");
        assertThat(check(u, PASSWORD).status()).isEqualTo(204);
        assertThat(jdbcTemplate.queryForObject("SELECT email_verified_at IS NULL FROM users WHERE id = ?", Boolean.class, u.id())).isTrue();
        assertError(postJson(VERIFY, json("currentPassword", PASSWORD)), 401, "UNAUTHORIZED");
        assertError(postJson(VERIFY, json("currentPassword", PASSWORD), "Authorization", "Bearer not-a-jwt"), 401, "UNAUTHORIZED");
        assertThat(postJson("/api/v1/me/logout-all", "", auth(u)).status()).isEqualTo(204);
        assertError(check(u, PASSWORD), 401, "UNAUTHORIZED");
        Account gone = verified("pv-gone@example.com");
        assertThat(withdraw(gone, PASSWORD).status()).isEqualTo(204);
        assertError(check(gone, PASSWORD), 401, "UNAUTHORIZED");
    }

    // ------------------------------------------------------------------ 한도

    @Test
    void mismatchesAreSharedAcrossTheThreeApisInAnyOrder() {
        Account a = verified("pv-shared@example.com");
        assertMismatch(check(a, WRONG));
        assertMismatch(change(a, WRONG));
        assertMismatch(withdraw(a, WRONG));
        assertMismatch(check(a, WRONG));
        assertThat(check(a, PASSWORD).status()).isEqualTo(204);   // 일치해도 앞의 실패 4회는 그대로다(되돌리는 것은 자기 예약뿐)
        assertThat(login(a, PASSWORD).status()).isEqualTo(200);   // 로그인 성공도 이 한도를 되돌리지 않는다
        assertThat(mismatches(a)).isEqualTo(4);
        assertMismatch(change(a, WRONG));                          // 5번째

        assertTooMany(check(a, PASSWORD), "900");
        assertTooMany(change(a, PASSWORD), "900");
        assertTooMany(withdraw(a, PASSWORD), "900");
        assertThat(mismatches(a)).isEqualTo(5);
        assertThat(RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.LOGIN_FAILURE_EMAIL, a.email())).isZero();
        assertThat(userExists(a.id())).isTrue();
    }

    private Res login(Account a, String password) {
        return postJson("/api/v1/auth/login", signupJson(a.email(), password));
    }

    @Test
    void tenAttemptsPerWindowIncludingMatchesPerUserWithExactWindowBoundary() {
        Account a = verified("pv-ten@example.com");
        Account b = verified("pv-other@example.com");
        for (int i = 1; i <= 10; i++) {
            Res r = i % 4 == 0 ? check(a, WRONG) : check(a, PASSWORD);   // 불일치 2회 포함
            assertThat(r.status()).as("attempt " + i).isEqualTo(i % 4 == 0 ? 400 : 204);
            assertThat(attempts(a)).isEqualTo(i);
        }
        assertTooMany(check(a, PASSWORD), "900");
        assertThat(mismatches(a)).isEqualTo(2);
        assertThat(check(b, PASSWORD).status()).isEqualTo(204);                    // 다른 사용자
        clock.set(WINDOW.plus(Duration.ofMinutes(15)).minusMillis(1));
        assertTooMany(check(a, PASSWORD), "1");                                    // 창 끝 1ms 전
        clock.set(WINDOW.plus(Duration.ofMinutes(15)));
        assertThat(check(a, PASSWORD).status()).isEqualTo(204);                    // 창 끝(제외) = 다음 창
        assertThat(attempts(a)).isOne();
    }

    @Test
    void theAttemptLimitDoesNotBlockTheWithdrawalItself() {
        Account a = verified("pv-independent@example.com");
        for (int i = 0; i < 10; i++) {
            assertThat(check(a, PASSWORD).status()).isEqualTo(204);
        }
        assertTooMany(check(a, PASSWORD), "900");
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);                 // 시도 한도는 확인 API만의 한도다
    }

    @Test
    void concurrentRequestsCannotExceedEitherLimit() {
        Account a = verified("pv-conc-a@example.com");
        List<Res> wrong = concurrently(12, i -> switch (i % 3) {
            case 0 -> check(a, WRONG);
            case 1 -> change(a, WRONG);
            default -> withdraw(a, WRONG);
        });
        assertThat(wrong.stream().filter(r -> r.status() == 400).count()).isEqualTo(5);
        assertThat(wrong.stream().filter(r -> r.status() == 429).count()).isEqualTo(7);
        assertThat(userExists(a.id())).isTrue();

        Account b = verified("pv-conc-b@example.com");
        concurrently(16, i -> check(b, PASSWORD));
        assertThat(attempts(b)).isEqualTo(10);                                     // 동시여도 10회를 넘지 않는다
        assertThat(mismatches(b)).isZero();                                        // 일치한 예약은 모두 되돌아간다
        assertTooMany(check(b, PASSWORD), "900");
    }

    // ------------------------------------------------------------------ 최종 검증을 대신하지 않음

    @Test
    void aSuccessfulCheckNeverReplacesTheFinalWithdrawalChecks() {
        Account changed = verified("pv-final-change@example.com");
        assertThat(check(changed, PASSWORD).status()).isEqualTo(204);
        assertThat(change(changed, PASSWORD).status()).isEqualTo(204);             // 다른 탭·기기에서 비밀번호 변경
        assertError(withdraw(changed, PASSWORD), 401, "UNAUTHORIZED");
        assertThat(userExists(changed.id())).isTrue();

        Account ended = verified("pv-final-logout@example.com");
        assertThat(check(ended, PASSWORD).status()).isEqualTo(204);
        assertThat(postJson("/api/v1/me/logout-all", "", auth(ended)).status()).isEqualTo(204);
        assertError(withdraw(ended, PASSWORD), 401, "UNAUTHORIZED");
        assertThat(userExists(ended.id())).isTrue();

        Account wrong = verified("pv-final-wrong@example.com");
        assertThat(check(wrong, PASSWORD).status()).isEqualTo(204);
        assertMismatch(withdraw(wrong, WRONG));
        assertThat(userExists(wrong.id())).isTrue();

        Account lastAdmin = admin("pv-final-admin@example.com");
        assertThat(check(lastAdmin, PASSWORD).status()).isEqualTo(204);
        assertError(withdraw(lastAdmin, PASSWORD), 409, "LAST_ADMIN_REQUIRED");
        assertThat(userExists(lastAdmin.id())).isTrue();
        assertThat(allWithdrawalAudits()).isZero();
    }
}
