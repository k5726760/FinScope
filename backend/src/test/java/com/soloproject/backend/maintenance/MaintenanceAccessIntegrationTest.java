package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;

/**
 * 점검 접근표 전 항목을 실제 HTTP로 확인한다 (SPEC §10.7 접근표·§10.1 판정 순서, PX X9).
 * <ul>
 *   <li>ON·UNKNOWN: 회원가입과 금융 API 17개는 503(본문 공통 형식·traceId, Retry-After), 차단된 요청은 업무 부수 효과가 없다.</li>
 *   <li>판정 순서 401(토큰 없음·잘못된 토큰) → 503 → 403(이메일 미인증·역할) → 404(소유권): 미인증 사용자·남의 리소스도 점검 중에는 503.</li>
 *   <li>로그인·계정 복구·JWT 예외 3개·이메일 인증 재요청·관리자 API·공개 조회는 차단하지 않는다. 일반 사용자의 관리자 API는 403.</li>
 *   <li>관리자는 점검 중에도 로그인해 해제할 수 있고, 해제 뒤(같은 인스턴스, 커밋 직후) 금융 API가 다시 동작한다.</li>
 * </ul>
 */
class MaintenanceAccessIntegrationTest extends MaintenanceApiTestSupport {

    /** 금융 API 17개 (EndpointAccessPolicyIntegrationTest의 EMAIL_VERIFIED 분류와 같다) */
    static final List<String[]> FINANCIAL = List.of(
            new String[] {"GET", "/api/v1/me/financial-profile"}, new String[] {"PUT", "/api/v1/me/financial-profile"},
            new String[] {"POST", "/api/v1/me/transactions"}, new String[] {"GET", "/api/v1/me/transactions"},
            new String[] {"GET", "/api/v1/me/transactions/1"}, new String[] {"PATCH", "/api/v1/me/transactions/1"},
            new String[] {"DELETE", "/api/v1/me/transactions/1"}, new String[] {"PATCH", "/api/v1/me/transactions/1/expense-type"},
            new String[] {"POST", "/api/v1/me/imports"}, new String[] {"GET", "/api/v1/me/imports"},
            new String[] {"GET", "/api/v1/me/imports/1"}, new String[] {"GET", "/api/v1/me/forecast"},
            new String[] {"GET", "/api/v1/me/runway"}, new String[] {"POST", "/api/v1/me/runway/simulations"},
            new String[] {"POST", "/api/v1/me/income-simulations"}, new String[] {"GET", "/api/v1/me/alerts"},
            new String[] {"PATCH", "/api/v1/me/alerts/1/read"});

    /** P7-B 조회 API 3개(금융 데이터 조회, 점검 중 차단). 금융 17개 목록은 그대로 두고 별도로 확인한다 */
    static final List<String> P7B_READS = List.of("/api/v1/me/spending/summary?period=THIS_MONTH",
            "/api/v1/me/spending/anomalies?period=THIS_MONTH", "/api/v1/me/budget/daily");

    /** PY Y2: 프로필 사진 3개(비금융, 점검 중 차단). 금융 17개 목록은 그대로 두고 별도로 확인한다 */
    static final List<String> PROFILE_IMAGE_METHODS = List.of("GET", "PUT", "DELETE");

    private Res call(String method, String path, String json, String... headers) {
        return switch (method) {
            case "GET" -> get(path, headers);
            case "POST" -> postJson(path, json, headers);
            case "PUT" -> putJson(path, json, headers);
            case "PATCH" -> patchJson(path, json, headers);
            case "DELETE" -> delete(path, headers);
            default -> throw new IllegalStateException(method);
        };
    }

    private static void assertBlocked(Res r, String code, String retryAfter, String what) {
        assertThat(r.status()).as(what + " " + r.body()).isEqualTo(503);
        assertThat(r.json().get("code").asString()).as(what).isEqualTo(code);
        assertThat(r.json().get("traceId").asString()).as(what).isNotBlank();
        assertThat(r.json().has("errors")).as(what).isFalse();
        assertThat(r.header("Retry-After")).as(what).isEqualTo(retryAfter);
    }

    @Test
    void onBlocksSignupAndFinancialApisInTheRequiredOrder() {
        Account verified = user("x9-user@example.com");
        Account unverified = unverifiedUser("x9-unverified@example.com");
        Account admin = admin("x9-admin@example.com");
        Instant end = clock.instant().plusSeconds(600);
        switchMode(admin, true, "정기 점검", end);
        assertOnOrUnknown("SERVICE_MAINTENANCE", "600", verified, unverified, admin);
    }

    @Test
    void unknownBlocksTheSameApisWithRetryAfter30AndIsNotOff() {
        Account verified = user("x9-user@example.com");
        Account unverified = unverifiedUser("x9-unverified@example.com");
        Account admin = admin("x9-admin@example.com");
        makeStatusUnknown();
        assertOnOrUnknown("SERVICE_STATUS_UNAVAILABLE", "30", verified, unverified, admin);
        Res status = get(STATUS);
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.json().get("mode").asString()).isEqualTo("UNKNOWN");
        // 관리자 조회도 상태 캐시와 무관하게 동작한다(운영 요약은 UNKNOWN을 그대로 보여 준다)
        Res summary = get("/api/v1/admin/ops/summary", auth(admin));
        assertThat(summary.status()).isEqualTo(200);
        assertThat(summary.json().get("serviceMode").asString()).isEqualTo("UNKNOWN");
    }

    private void assertOnOrUnknown(String code, String retryAfter, Account verified, Account unverified, Account admin) {
        long users = jdbcTemplate.queryForObject("SELECT count(*) FROM users", Long.class);
        // 1) 금융 API 17개: 인증·미인증 모두 503, 토큰 없음·잘못된 토큰은 401
        for (String[] e : FINANCIAL) {
            String what = e[0] + " " + e[1];
            assertBlocked(call(e[0], e[1], "{}", auth(verified)), code, retryAfter, what + " verified");
            assertBlocked(call(e[0], e[1], "{}", auth(unverified)), code, retryAfter, what + " unverified(403 전 503)");
            Res anonymous = call(e[0], e[1], "{}");
            assertThat(anonymous.status()).as(what + " anonymous").isEqualTo(401);
            assertThat(anonymous.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
            assertThat(call(e[0], e[1], "{}", "Authorization", "Bearer not-a-jwt").status()).as(what + " bad jwt").isEqualTo(401);
        }
        // 1-0) P7-B 조회 3개: 인증·미인증 모두 503(403 전 503), 토큰 없음 401
        for (String path : P7B_READS) {
            assertBlocked(get(path, auth(verified)), code, retryAfter, "GET " + path + " verified");
            assertBlocked(get(path, auth(unverified)), code, retryAfter, "GET " + path + " unverified");
            assertThat(get(path).status()).as("GET " + path + " anonymous").isEqualTo(401);
        }
        // 1-1) PY Y2 프로필 사진 3개: 인증·미인증 모두 503(PUT의 403 전 503), 토큰 없음 401. 요청 제한을 세지 않고 사진·버전 변화 없음
        byte[] png = com.soloproject.backend.support.ProfileImageFixtures.png(64, 64, java.awt.Color.RED);
        for (String m : PROFILE_IMAGE_METHODS) {
            String what = m + " /api/v1/me/profile-image";
            for (Account a : new Account[] {verified, unverified}) {
                String[] h = auth(a, "If-Match", "\"0\"");
                Res r = switch (m) {
                    case "PUT" -> putMultipartFile("/api/v1/me/profile-image", "me.png", "image/png", png, false, h);
                    default -> call(m, "/api/v1/me/profile-image", "{}", h);
                };
                assertBlocked(r, code, retryAfter, what + " " + a.email());
            }
            assertThat(call(m, "/api/v1/me/profile-image", "{}").status()).as(what + " anonymous").isEqualTo(401);
        }
        assertThat(RateLimiterTestAccess.currentCount(rateLimiter,
                com.soloproject.backend.global.ratelimit.RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER, Long.toString(verified.id()))).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE profile_image_key IS NOT NULL OR profile_version <> 0",
                Long.class)).isZero();
        // 1-2) PY Y3 회원 탈퇴: 이메일 인증 예외이지만 점검 중 차단. 인증·미인증 모두 503(맞는 비밀번호여도), 토큰 없음 401.
        //      비밀번호 확인 전 차단이라 불일치 카운트를 세지 않고 사용자·감사 변화 없음
        for (Account a : new Account[] {verified, unverified, admin}) {
            assertBlocked(postJson("/api/v1/me/withdrawal", json("currentPassword", PASSWORD), auth(a)), code, retryAfter,
                    "withdrawal " + a.email());
            assertThat(RateLimiterTestAccess.currentCount(rateLimiter,
                    com.soloproject.backend.global.ratelimit.RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, Long.toString(a.id()))).isZero();
        }
        assertThat(postJson("/api/v1/me/withdrawal", json("currentPassword", PASSWORD)).status()).as("withdrawal anonymous").isEqualTo(401);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL'", Long.class))
                .isZero();
        // 1-3) 2026-12-24 현재 비밀번호 확인: 회원 탈퇴와 같이 점검 중 차단. 두 한도 모두 세지 않는다
        for (Account a : new Account[] {verified, unverified, admin}) {
            assertBlocked(postJson("/api/v1/me/password-verification", json("currentPassword", PASSWORD), auth(a)), code, retryAfter,
                    "password-verification " + a.email());
            for (var policy : new com.soloproject.backend.global.ratelimit.RateLimitPolicy[] {
                    com.soloproject.backend.global.ratelimit.RateLimitPolicy.PASSWORD_VERIFICATION_USER,
                    com.soloproject.backend.global.ratelimit.RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER}) {
                assertThat(RateLimiterTestAccess.currentCount(rateLimiter, policy, Long.toString(a.id()))).as(policy.name()).isZero();
            }
        }
        assertThat(postJson("/api/v1/me/password-verification", json("currentPassword", PASSWORD)).status())
                .as("password-verification anonymous").isEqualTo(401);
        // 2) 앞으로 생길 /me 하위 경로도 차단(존재하지 않아도 404 전에 503)
        assertBlocked(get("/api/v1/me/future-api", auth(verified)), code, retryAfter, "future /me");
        // 3) 회원가입: 익명 503(익명 거부 401로 바뀌지 않음), 잘못된 토큰은 401, 사용자 행 없음
        assertBlocked(postJson("/api/v1/auth/signup", signupJson("x9-new@example.com", PASSWORD)), code, retryAfter, "signup");
        assertThat(postJson("/api/v1/auth/signup", signupJson("x9-new2@example.com", PASSWORD), "Authorization", "Bearer not-a-jwt").status())
                .isEqualTo(401);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(users);
        // 4) 차단된 쓰기 요청은 부수 효과가 없다
        Res tx = postJson("/api/v1/me/transactions", json("transactedOn", "2026-12-01", "description", "점검 중", "amount", 1000,
                "txType", "EXPENSE", "category", "Groceries", "accountName", "Cash"), auth(verified, "Idempotency-Key", "x9-blocked-1"));
        assertBlocked(tx, code, retryAfter, "manual transaction");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Long.class)).isZero();
        // 5) 차단하지 않는 API: JWT 예외 3개, 이메일 인증 재요청, 로그인, 계정 복구, 공개 조회
        Res me = get("/api/v1/me", auth(verified));
        assertThat(me.status()).isEqualTo(200);
        assertThat(putJson("/api/v1/me/password", "{}", auth(verified)).status()).isEqualTo(400);   // 입력 검증까지 진행(503 아님)
        assertThat(postJson("/api/v1/auth/email-verification/request", "", auth(unverified)).status()).isNotEqualTo(503);
        assertThat(postJson("/api/v1/auth/email-verification/confirm", json("token", "x".repeat(43))).status()).isEqualTo(400);
        RateLimiterTestAccess.reset(rateLimiter);
        assertThat(postJson("/api/v1/auth/password-reset/request", json("email", "x9-nobody@example.com")).status()).isEqualTo(202);
        for (String path : new String[] {"/api/health", "/api/v1/categories", "/api/v1/notices", "/api/v1/maintenance", STATUS}) {
            assertThat(get(path).status()).as(path).isEqualTo(200);
        }
        // 6) 관리자: 점검 중에도 로그인·관리자 API, 일반 사용자의 관리자 API는 403(503 아님)
        Account relogged = new Account(admin.id(), admin.email(), loginJwt(admin.email()));
        // UNKNOWN은 이 테스트에서 행을 지워 만든다: 그때 관리자 점검 모드 조회는 읽을 행이 없으므로 목록에서 뺀다(ON에서는 확인)
        List<String> adminPaths = "SERVICE_MAINTENANCE".equals(code)
                ? List.of(SERVICE_MODE, WINDOWS, "/api/v1/admin/admins", "/api/v1/admin/audit-logs", "/api/v1/admin/notices", "/api/v1/admin/ops/summary")
                : List.of(WINDOWS, "/api/v1/admin/admins", "/api/v1/admin/audit-logs", "/api/v1/admin/notices", "/api/v1/admin/ops/summary");
        for (String path : adminPaths) {
            assertThat(get(path, auth(relogged)).status()).as(path).isEqualTo(200);
            Res forbidden = get(path, auth(verified));
            assertThat(forbidden.status()).as(path).isEqualTo(403);
            assertThat(forbidden.json().get("code").asString()).isEqualTo("FORBIDDEN");
        }
        // 7) 로그아웃 예외도 차단하지 않는다(마지막: 이 사용자의 토큰이 무효가 된다)
        assertThat(postJson("/api/v1/me/logout-all", "", auth(verified)).status()).isEqualTo(204);
    }

    @Test
    void adminCanUnlockDuringMaintenanceAndFinancialApisWorkRightAfterCommit() {
        Account verified = user("x9-user@example.com");
        Account admin = admin("x9-admin@example.com");
        switchMode(admin, true, null, null);
        Res blocked = get("/api/v1/me/transactions", auth(verified));
        assertBlocked(blocked, "SERVICE_MAINTENANCE", null, "no expected end → Retry-After 생략");
        // 관리자는 다시 로그인해 해제한다(상태 캐시와 무관하게 DB 값을 읽고 쓴다)
        Account relogged = new Account(admin.id(), admin.email(), loginJwt(admin.email()));
        Res current = get(SERVICE_MODE, auth(relogged));
        assertThat(current.status()).isEqualTo(200);
        assertThat(current.json().get("enabled").asBoolean()).isTrue();
        Res off = putMode(relogged, current.header("ETag"), modeBody(false, null, null));
        assertThat(off.status()).as(off.body()).isEqualTo(200);
        assertThat(get("/api/v1/me/transactions", auth(verified)).status()).isEqualTo(200);   // 같은 인스턴스: 커밋 직후 반영
        assertThat(postJson("/api/v1/auth/signup", signupJson("x9-after@example.com", PASSWORD)).status()).isEqualTo(201);
    }

    @Test
    void ownershipCheckIsNotReachedDuringMaintenance() {
        Account owner = user("x9-owner@example.com");
        Account other = user("x9-other@example.com");
        Account admin = admin("x9-admin@example.com");
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2026-12-01", "description", "내 거래", "amount", 1000,
                "txType", "EXPENSE", "category", "Groceries", "accountName", "Cash"), auth(owner, "Idempotency-Key", "x9-own-1"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        long id = created.json().get("transaction").get("id").asLong();   // 응답: {"transaction":{...},"possibleDuplicates":[...]}
        assertThat(get("/api/v1/me/transactions/" + id, auth(other)).status()).isEqualTo(404);   // OFF: 소유권 404
        switchMode(admin, true, null, clock.instant().minusSeconds(5));                          // 지난 종료 예정: Retry-After 생략
        assertBlocked(get("/api/v1/me/transactions/" + id, auth(other)), "SERVICE_MAINTENANCE", null, "other's resource");
        assertBlocked(get("/api/v1/me/transactions/" + id, auth(owner)), "SERVICE_MAINTENANCE", null, "own resource");
    }

    @Test
    void retryAfterIsCappedAtOneDay() {
        Account verified = user("x9-user@example.com");
        Account admin = admin("x9-admin@example.com");
        switchMode(admin, true, null, clock.instant().plusSeconds(3 * 86_400));
        assertBlocked(get("/api/v1/me/alerts", auth(verified)), "SERVICE_MAINTENANCE", "86400", "cap");
    }
}
