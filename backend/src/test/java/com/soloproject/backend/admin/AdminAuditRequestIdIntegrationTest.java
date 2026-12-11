package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * 감사 detail의 requestId 출처 (2026-12-11 PX X7 보안 보완, SPEC §10.5 X7 구현 C).
 * 서버가 직접 만든 요청 ID만 감사 기록에 남고, 클라이언트가 보낸 {@code X-Request-Id}(토큰·비밀번호 모양, UUID 포함)는 원문이 감사 기록과
 * 감사 조회 응답에 없다. 응답 헤더·오류 traceId의 기존 계약과 필수 감사 항목은 그대로다. 값은 모두 합성 값이다.
 */
class AdminAuditRequestIdIntegrationTest extends AdminApiTestSupport {

    private static final String UUID_PATTERN = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";

    private static String syntheticTokenShaped() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (255 - i * 5);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Map<String, Object> lastAudit() {
        return jdbcTemplate.queryForMap("SELECT actor_user_id, action, target_type, target_id, detail::text AS detail "
                + "FROM admin_audit_logs ORDER BY id DESC LIMIT 1");
    }

    private String auditLogsBody(Account admin) {
        Res r = get("/api/v1/admin/audit-logs?limit=100", "Authorization", bearer(admin.jwt()));
        assertThat(r.status()).isEqualTo(200);
        return r.body();
    }

    /** 필수 감사 항목이 정상 저장되고 requestId 키만 없는지 */
    private void assertAuditWithoutRequestId(Account admin, long targetId, String action, String from, String to, String supplied) {
        Map<String, Object> audit = lastAudit();
        assertThat(((Number) audit.get("actor_user_id")).longValue()).isEqualTo(admin.id());
        assertThat(audit.get("action")).isEqualTo(action);
        assertThat(audit.get("target_type")).isEqualTo("USER");
        assertThat(((Number) audit.get("target_id")).longValue()).isEqualTo(targetId);
        JsonNode d = JSON.readTree((String) audit.get("detail"));
        assertThat(d.properties()).hasSize(3);
        assertThat(d.get("fromRole").asString()).isEqualTo(from);
        assertThat(d.get("toRole").asString()).isEqualTo(to);
        assertThat(d.get("source").asString()).isEqualTo("API");
        assertThat(d.has("requestId")).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE detail::text LIKE ?", Long.class,
                "%" + supplied + "%")).isZero();
    }

    @Test
    void clientSuppliedValuesKeepHttpContractButAreNeverStoredInAudit() {
        Account admin = admin("x7-rid-admin@example.com");
        String[] supplied = {
            syntheticTokenShaped(),                      // 1. 계정 토큰 원문 모양(43자 Base64URL)
            "Synthetic.Cred-2026:x7",                    // 2. 허용 문자로만 된 비밀번호 모양
            "3f2b8c1e-9a4d-4e7f-8b21-6c5d4e3f2a10"      // 3. 클라이언트가 직접 만든 정상 UUID
        };
        assertThat(supplied[0]).hasSize(43);
        long expectedAudits = 0;
        for (int i = 0; i < supplied.length; i++) {
            String value = supplied[i];
            Account target = user("x7-rid-target" + i + "@example.com");

            Res grant = changeRole(admin, target.id(), "ROLE_ADMIN", "X-Request-Id", value);
            assertThat(grant.status()).as(value).isEqualTo(200);
            assertThat(grant.header("X-Request-Id")).isEqualTo(value);              // 기존 HTTP 계약 유지
            assertThat(auditCount()).isEqualTo(++expectedAudits);
            assertAuditWithoutRequestId(admin, target.id(), "ROLE_GRANT", "ROLE_USER", "ROLE_ADMIN", value);

            Res revoke = changeRole(admin, target.id(), "ROLE_USER", "X-Request-Id", value);
            assertThat(revoke.status()).isEqualTo(200);
            assertThat(revoke.header("X-Request-Id")).isEqualTo(value);
            assertThat(auditCount()).isEqualTo(++expectedAudits);
            assertAuditWithoutRequestId(admin, target.id(), "ROLE_REVOKE", "ROLE_ADMIN", "ROLE_USER", value);

            assertThat(auditLogsBody(admin)).doesNotContain(value);                   // 감사 조회 응답에도 원문 없음
        }
    }

    @Test
    void missingHeaderStoresTheServerGeneratedIdThatTheResponseCarries() {
        Account admin = admin("x7-rid-admin@example.com");
        Account target = user("x7-rid-target@example.com");
        Res r = changeRole(admin, target.id(), "ROLE_ADMIN");
        assertThat(r.status()).isEqualTo(200);
        String id = r.header("X-Request-Id");
        assertThat(id).matches(UUID_PATTERN);

        JsonNode d = JSON.readTree((String) lastAudit().get("detail"));
        assertThat(d.properties()).hasSize(4);
        assertThat(d.get("requestId").asString()).isEqualTo(id);
        JsonNode item = JSON.readTree(auditLogsBody(admin)).get("items").get(0);
        assertThat(item.get("detail").get("requestId").asString()).isEqualTo(id);   // 로그·응답과 감사 기록의 추적 연결
    }

    @Test
    void invalidHeaderIsReplacedAndOnlyTheReplacementIsStored() {
        Account admin = admin("x7-rid-admin@example.com");
        String[] invalid = {"bad id with spaces", "x".repeat(101), "x7-rid-admin@example.com"};
        for (int i = 0; i < invalid.length; i++) {
            Account target = user("x7-rid-invalid" + i + "@example.com");
            Res r = changeRole(admin, target.id(), "ROLE_ADMIN", "X-Request-Id", invalid[i]);
            assertThat(r.status()).isEqualTo(200);
            String id = r.header("X-Request-Id");
            assertThat(id).matches(UUID_PATTERN).isNotEqualTo(invalid[i]);
            JsonNode d = JSON.readTree((String) lastAudit().get("detail"));
            assertThat(d.get("requestId").asString()).isEqualTo(id);
            assertThat((String) lastAudit().get("detail")).doesNotContain(invalid[i]);
        }
    }

    @Test
    void errorTraceIdContractIsUnchangedAndFailedChangesWriteNoAudit() {
        Account admin = admin("x7-rid-admin@example.com");
        Account normal = user("x7-rid-normal@example.com");
        String supplied = syntheticTokenShaped();

        Res conflict = changeRole(admin, admin.id(), "ROLE_USER", "X-Request-Id", supplied);       // 마지막 관리자 회수
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.json().get("code").asString()).isEqualTo("LAST_ADMIN_REQUIRED");
        assertThat(conflict.json().get("traceId").asString()).isEqualTo(supplied);
        assertThat(conflict.header("X-Request-Id")).isEqualTo(supplied);

        Res forbidden = changeRole(normal, admin.id(), "ROLE_USER", "X-Request-Id", supplied);
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(forbidden.json().get("traceId").asString()).isEqualTo(supplied);

        Res unauthorized = putJson("/api/v1/admin/users/" + admin.id() + "/role", json("role", "ROLE_USER"), "X-Request-Id", supplied);
        assertThat(unauthorized.status()).isEqualTo(401);
        assertThat(unauthorized.json().get("traceId").asString()).isEqualTo(supplied);

        Res notFound = changeRole(admin, Long.MAX_VALUE / 2, "ROLE_ADMIN");
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.json().get("traceId").asString()).isEqualTo(notFound.header("X-Request-Id")).matches(UUID_PATTERN);

        assertThat(auditCount()).isZero();
        assertThat(adminCount()).isOne();
    }
}
