package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 통합 테스트 (PX X8 D7, X7 결함 보완): 역할 변경 요청은 엄격 DTO다. 정의되지 않은 필드가 있으면 실제 HTTP 경로에서 400 INVALID_REQUEST이고
 * 역할·token_version·감사 기록이 그대로이며 대상의 기존 토큰도 유효하다. 정상 요청 계약(200, 바뀌면 token_version + 1·감사 1건)은 그대로다.
 * (X7 시점에는 알 수 없는 필드를 무시하고 200으로 처리했다: 설계 검토에서 발견한 등록 누락)
 */
class AdminRoleStrictBodyIntegrationTest extends AdminApiTestSupport {

    @Test
    void unknownFieldsAreRejectedWithoutChangingAnything() {
        Account admin = admin("x8-admin@example.com");
        Account target = user("x8-target@example.com");
        Map<String, Object> before = state(target.id());
        String path = "/api/v1/admin/users/" + target.id() + "/role";
        for (String body : new String[] {"{\"role\":\"ROLE_ADMIN\",\"tokenVersion\":0}", "{\"role\":\"ROLE_ADMIN\",\"userId\":1}",
                "{\"role\":\"ROLE_ADMIN\",\"extra\":null}", "{\"rol\":\"ROLE_ADMIN\"}"}) {
            Res r = putJson(path, body, "Authorization", bearer(admin.jwt()));
            assertThat(r.status()).as(body).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(r.json().get("errors").get(0).get("reason").asString()).isEqualTo("unknown or not allowed field");
        }
        assertThat(state(target.id())).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(tokenWorks(target.jwt())).isTrue();

        Res ok = changeRole(admin, target.id(), "ROLE_ADMIN");   // 정상 계약 그대로
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.json().get("changed").asBoolean()).isTrue();
        assertThat(role(target.id())).isEqualTo("ROLE_ADMIN");
        assertThat(tokenVersion(target.id())).isEqualTo(((Number) before.get("token_version")).longValue() + 1);
        assertThat(auditCount()).isOne();
    }
}
