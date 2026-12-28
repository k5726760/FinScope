package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * X13 오류 문구 개선 1-1·1-3 (2026-12-15 사용자 승인) 통합 테스트: 실제 HTTP 응답의 문구만 바뀌고 상태·코드·응답 형식·판정 순서와
 * 데이터는 그대로인지 확인한다.
 * <ul>
 *   <li>1-1 마지막 관리자 회수 409 LAST_ADMIN_REQUIRED 문구, 역할·token_version·감사 불변</li>
 *   <li>1-3 일반 사용자·이메일 미인증 사용자의 관리자 API(보안 규칙 거부) 403 FORBIDDEN 관리자 문구. 잠금 뒤 서비스 재확인 거부의 같은 문구는
 *       각 RoleLock 통합 테스트가 확인한다</li>
 *   <li>적용 제외 유지: 401, EMAIL_NOT_VERIFIED, 경로 없음 404 공통 문구. 관리자 대상 사용자 없음 404는 2026-12-26 P7-10에서 전용 문구로 바뀌었다</li>
 * </ul>
 */
class AdminErrorMessageX13IntegrationTest extends AdminApiTestSupport {

    private static final String ADMIN_MESSAGE = "관리자 권한이 필요한 기능입니다.";

    private static void assertForbiddenAdmin(Res r, String what) {
        assertThat(r.status()).as(what + " " + r.body()).isEqualTo(403);
        assertThat(r.json().get("code").asString()).as(what).isEqualTo("FORBIDDEN");
        assertThat(r.json().get("message").asString()).as(what).isEqualTo(ADMIN_MESSAGE);
        assertThat(r.json().propertyNames()).as(what).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    @Test
    void lastAdminRevokeIs409WithTheNewMessageAndChangesNothing() {
        Account only = admin("x13m-only@example.com");
        Map<String, Object> before = state(only.id());

        Res r = changeRole(only, only.id(), "ROLE_USER");

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("LAST_ADMIN_REQUIRED");
        assertThat(r.json().get("message").asString())
                .isEqualTo("관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요.");
        assertThat(r.json().has("errors")).isFalse();
        assertThat(state(only.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(adminCount()).isOne();
        assertThat(tokenWorks(only.jwt())).isTrue();
    }

    @Test
    void everyAdminApiDeniesNonAdminsWith403AndTheSameAdminMessage() {
        Account admin = admin("x13m-admin@example.com");
        Account normal = user("x13m-normal@example.com");
        Account unverified = unverified("x13m-unverified@example.com");
        Map<String, Object> adminBefore = state(admin.id());
        Map<String, Object> normalBefore = state(normal.id());
        long audits = auditCount();

        for (Account a : List.of(normal, unverified)) {
            String auth = bearer(a.jwt());
            String who = a.email();
            assertForbiddenAdmin(putJson("/api/v1/admin/users/" + admin.id() + "/role", json("role", "ROLE_USER"),
                    "Authorization", auth), who + " role");
            assertForbiddenAdmin(get("/api/v1/admin/admins", "Authorization", auth), who + " admins");
            assertForbiddenAdmin(get("/api/v1/admin/audit-logs", "Authorization", auth), who + " audit-logs");
            assertForbiddenAdmin(get("/api/v1/admin/ops/summary", "Authorization", auth), who + " ops");
            assertForbiddenAdmin(get("/api/v1/admin/notices", "Authorization", auth), who + " notices");
            assertForbiddenAdmin(postJson("/api/v1/admin/notices", json("title", "t", "body", "b", "pinned", false),
                    "Authorization", auth), who + " notice create");
            assertForbiddenAdmin(get("/api/v1/admin/maintenance-windows", "Authorization", auth), who + " windows");
            assertForbiddenAdmin(get("/api/v1/admin/service-mode", "Authorization", auth), who + " service-mode");
            assertForbiddenAdmin(putJson("/api/v1/admin/service-mode", json("enabled", true), "Authorization", auth,
                    "If-Match", "\"0\""), who + " service-mode put");
        }

        // 실패한 요청은 아무것도 바꾸지 않는다
        assertThat(state(admin.id())).isEqualTo(adminBefore);
        assertThat(state(normal.id())).isEqualTo(normalBefore);
        assertThat(auditCount()).isEqualTo(audits);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notices", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows", Long.class)).isZero();
    }

    @Test
    void excludedResponsesKeepTheirExistingMessages() {
        Account admin = admin("x13m-admin2@example.com");
        Account unverified = unverified("x13m-unverified2@example.com");

        // 401은 그대로 (403보다 먼저)
        Res anonymous = get("/api/v1/admin/admins");
        assertThat(anonymous.status()).isEqualTo(401);
        assertThat(anonymous.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(anonymous.json().get("message").asString()).isEqualTo("로그인이 필요합니다.");

        // 금융 API의 이메일 미인증 거부는 기존 EMAIL_NOT_VERIFIED 문구
        Res me = get("/api/v1/me/transactions", "Authorization", bearer(unverified.jwt()));
        assertThat(me.status()).isEqualTo(403);
        assertThat(me.json().get("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(me.json().get("message").asString()).isEqualTo("이메일 인증이 필요한 기능입니다. 인증을 완료한 후 이용해 주세요.");

        // 관리자 대상 사용자 없음은 회원 확인 API와 같은 문구 (2026-12-26 P7-10, 상태·코드는 그대로)
        Res missing = changeRole(admin, admin.id() + 10_000, "ROLE_ADMIN");
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(missing.json().get("message").asString()).isEqualTo("회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.");

        // 경로 없음 404도 공통 문구
        Res unknown = get("/api/v1/me/no-such-path-x13", "Authorization", bearer(admin.jwt()));
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(unknown.json().get("message").asString()).isEqualTo("요청한 정보를 찾을 수 없습니다.");
        assertThat(auditCount()).isZero();
    }
}
