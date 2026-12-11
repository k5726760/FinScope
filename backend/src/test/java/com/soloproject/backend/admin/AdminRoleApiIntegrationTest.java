package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X7, SPEC §10.5, API §9.3, AGENTS §9.5 관리자): {@code PUT /api/v1/admin/users/{userId}/role}의 권한·결과·오류·감사·토큰 무효화.
 * 실패한 요청은 역할·token_version·감사 기록이 모두 그대로인지 확인한다.
 */
class AdminRoleApiIntegrationTest extends AdminApiTestSupport {

    private Map<String, Object> lastAudit() {
        return jdbcTemplate.queryForMap("SELECT actor_user_id, action, target_type, target_id, detail::text AS detail, created_at "
                + "FROM admin_audit_logs ORDER BY id DESC LIMIT 1");
    }

    private JsonNode detail(Map<String, Object> audit) {
        return JSON.readTree((String) audit.get("detail"));
    }

    @Test
    void requiresAuthenticationAndAdminRole() {
        Account target = user("x7-target@example.com");
        Account normal = user("x7-normal@example.com");
        Account unverified = unverified("x7-unverified@example.com");
        Map<String, Object> before = state(target.id());

        Res anonymous = putJson("/api/v1/admin/users/" + target.id() + "/role", json("role", "ROLE_ADMIN"));
        assertThat(anonymous.status()).isEqualTo(401);
        assertThat(anonymous.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        for (Account a : new Account[] {normal, unverified}) {
            Res forbidden = changeRole(a, target.id(), "ROLE_ADMIN");
            assertThat(forbidden.status()).isEqualTo(403);
            assertThat(forbidden.json().get("code").asString()).isEqualTo("FORBIDDEN");
        }
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
    }

    @Test
    void missingTargetIs404AndChangesNothing() {
        Account admin = admin("x7-admin@example.com");
        Res r = changeRole(admin, admin.id() + 10_000, "ROLE_ADMIN");
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(auditCount()).isZero();
        assertThat(tokenVersion(admin.id())).isZero();
    }

    @Test
    void invalidBodyIs400() {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        for (String body : new String[] {json("role", "ROLE_ROOT"), json("role", "role_admin"), "{}", json("role", null)}) {
            Res r = putJson("/api/v1/admin/users/" + target.id() + "/role", body, "Authorization", bearer(admin.jwt()));
            assertThat(r.status()).as(body).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(r.json().get("errors").get(0).get("field").asString()).isEqualTo("role");
        }
        Res badPath = putJson("/api/v1/admin/users/abc/role", json("role", "ROLE_ADMIN"), "Authorization", bearer(admin.jwt()));
        assertThat(badPath.status()).isEqualTo(400);
        assertThat(role(target.id())).isEqualTo("ROLE_USER");
        assertThat(auditCount()).isZero();
    }

    @Test
    void grantPromotesBumpsTokenVersionWritesAuditAndInvalidatesTargetTokens() {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        Map<String, Object> before = state(target.id());

        Res r = changeRole(admin, target.id(), "ROLE_ADMIN", "X-Request-Id", "trace-x7-grant");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("userId").asLong()).isEqualTo(target.id());
        assertThat(r.json().get("role").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(r.json().get("changed").asBoolean()).isTrue();
        assertThat(r.json().properties()).hasSize(3);

        Map<String, Object> after = state(target.id());
        assertThat(after.get("role")).isEqualTo("ROLE_ADMIN");
        assertThat(((Number) after.get("token_version")).longValue()).isEqualTo(((Number) before.get("token_version")).longValue() + 1);
        assertThat(after.get("password_hash")).isEqualTo(before.get("password_hash"));
        assertThat(after.get("ledger_version")).isEqualTo(before.get("ledger_version"));
        assertThat(after.get("analysis_version")).isEqualTo(before.get("analysis_version"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Long.class)).isZero();   // 분석 이벤트 없음

        assertThat(auditCount()).isOne();
        Map<String, Object> audit = lastAudit();
        assertThat(((Number) audit.get("actor_user_id")).longValue()).isEqualTo(admin.id());
        assertThat(audit.get("action")).isEqualTo("ROLE_GRANT");
        assertThat(audit.get("target_type")).isEqualTo("USER");
        assertThat(((Number) audit.get("target_id")).longValue()).isEqualTo(target.id());
        JsonNode d = detail(audit);
        // 2026-12-11 보안 보완(의도된 계약 변경): 클라이언트가 보낸 X-Request-Id는 응답 헤더로는 그대로 돌아오지만 감사 기록에는 남지 않는다
        // (이전 기대값: detail 4개 키, requestId = "trace-x7-grant"). 서버 생성 ID 저장은 AdminAuditRequestIdIntegrationTest.
        assertThat(r.header("X-Request-Id")).isEqualTo("trace-x7-grant");
        assertThat(d.properties()).hasSize(3);
        assertThat(d.get("fromRole").asString()).isEqualTo("ROLE_USER");
        assertThat(d.get("toRole").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(d.get("source").asString()).isEqualTo("API");
        assertThat(d.has("requestId")).isFalse();
        assertThat((String) audit.get("detail")).doesNotContain("trace-x7-grant");
        assertThat((String) audit.get("detail")).doesNotContain(target.email(), admin.email(), PASSWORD, admin.jwt(), target.jwt(),
                "Bearer", (String) before.get("password_hash"));

        assertThat(tokenWorks(target.jwt())).isFalse();                       // 기존 토큰 401
        assertThat(get("/api/v1/me", "Authorization", bearer(target.jwt())).status()).isEqualTo(401);
        String fresh = login(target.email());
        assertThat(get("/api/v1/admin/admins", "Authorization", bearer(fresh)).status()).isEqualTo(200);
        assertThat(tokenWorks(admin.jwt())).isTrue();                         // 행위자 토큰은 그대로
    }

    @Test
    void invalidRequestIdIsReplacedByTheFilterValue() {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        Res r = changeRole(admin, target.id(), "ROLE_ADMIN", "X-Request-Id", "bad id with spaces");
        assertThat(r.status()).isEqualTo(200);
        String stored = detail(lastAudit()).get("requestId").asString();
        assertThat(stored).isNotEqualTo("bad id with spaces").matches("^[A-Za-z0-9._:-]{1,100}$");
        // 2026-12-11 보안 보완: 저장된 값은 필터가 만든 서버 생성 ID 그 자체(응답 헤더와 같은 UUID)다
        assertThat(stored).isEqualTo(r.header("X-Request-Id")).matches("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    }

    @Test
    void grantToUnverifiedTargetIs400AndChangesNothing() {
        Account admin = admin("x7-admin@example.com");
        Account target = unverified("x7-unverified@example.com");
        Map<String, Object> before = state(target.id());

        Res r = changeRole(admin, target.id(), "ROLE_ADMIN");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("code").asString()).isEqualTo("TARGET_EMAIL_NOT_VERIFIED");
        assertThat(r.json().has("errors")).isFalse();
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(tokenWorks(target.jwt())).isTrue();
    }

    @Test
    void revokeDemotesAnotherAdminAndInvalidatesItsTokens() {
        Account a = admin("x7-a@example.com");
        Account b = admin("x7-b@example.com");
        Res r = changeRole(a, b.id(), "ROLE_USER");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("changed").asBoolean()).isTrue();
        assertThat(role(b.id())).isEqualTo("ROLE_USER");
        assertThat(tokenVersion(b.id())).isOne();
        Map<String, Object> audit = lastAudit();
        assertThat(audit.get("action")).isEqualTo("ROLE_REVOKE");
        assertThat(detail(audit).get("fromRole").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(detail(audit).get("toRole").asString()).isEqualTo("ROLE_USER");
        assertThat(tokenWorks(b.jwt())).isFalse();
        String fresh = login(b.email());
        assertThat(get("/api/v1/admin/admins", "Authorization", bearer(fresh)).status()).isEqualTo(403);
    }

    @Test
    void revokingTheLastAdminIs409AndChangesNothing() {
        Account only = admin("x7-only@example.com");
        Map<String, Object> before = state(only.id());
        Res r = changeRole(only, only.id(), "ROLE_USER");
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("LAST_ADMIN_REQUIRED");
        assertThat(state(only.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(adminCount()).isOne();
        assertThat(tokenWorks(only.jwt())).isTrue();
    }

    @Test
    void selfRevokeIsAllowedWhenAnotherAdminRemainsAndTheOwnTokenStopsWorking() {
        Account a = admin("x7-a@example.com");
        admin("x7-b@example.com");
        Res r = changeRole(a, a.id(), "ROLE_USER");
        assertThat(r.status()).isEqualTo(200);
        assertThat(role(a.id())).isEqualTo("ROLE_USER");
        assertThat(adminCount()).isOne();
        assertThat(tokenWorks(a.jwt())).isFalse();
        assertThat(changeRole(a, a.id(), "ROLE_ADMIN").status()).isEqualTo(401);
    }

    @Test
    void sameRoleIsNoOpWithoutVersionOrAudit() {
        Account a = admin("x7-a@example.com");
        Account b = admin("x7-b@example.com");
        Account normal = user("x7-normal@example.com");
        Map<String, Object> bBefore = state(b.id());
        Map<String, Object> normalBefore = state(normal.id());

        Res grantAgain = changeRole(a, b.id(), "ROLE_ADMIN");
        assertThat(grantAgain.status()).isEqualTo(200);
        assertThat(grantAgain.json().get("changed").asBoolean()).isFalse();
        assertThat(grantAgain.json().get("role").asString()).isEqualTo("ROLE_ADMIN");
        Res revokeUser = changeRole(a, normal.id(), "ROLE_USER");
        assertThat(revokeUser.status()).isEqualTo(200);
        assertThat(revokeUser.json().get("changed").asBoolean()).isFalse();
        Res selfSame = changeRole(a, a.id(), "ROLE_ADMIN");
        assertThat(selfSame.json().get("changed").asBoolean()).isFalse();

        assertThat(state(b.id())).isEqualTo(bBefore);
        assertThat(state(normal.id())).isEqualTo(normalBefore);
        assertThat(auditCount()).isZero();
        assertThat(tokenWorks(b.jwt())).isTrue();
        assertThat(tokenWorks(normal.jwt())).isTrue();
    }

    @Test
    void noOpForUnverifiedUserTargetStaysNoOp() {
        Account a = admin("x7-a@example.com");
        Account target = unverified("x7-unverified@example.com");
        Res r = changeRole(a, target.id(), "ROLE_USER");   // 같은 역할: 이메일 인증 확인 전에 no-op
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("changed").asBoolean()).isFalse();
        assertThat(auditCount()).isZero();
    }
}
