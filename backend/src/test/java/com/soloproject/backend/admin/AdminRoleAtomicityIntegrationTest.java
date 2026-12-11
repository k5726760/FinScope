package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 통합 테스트 (PX X7, SPEC §10.5 "하나라도 실패하면 전체 롤백", AGENTS §9.5): 역할 UPDATE + token_version + 1 뒤의 감사 INSERT가 실패하면
 * 같은 트랜잭션 전체가 롤백된다(역할·token_version 그대로, 감사 기록 없음, 대상의 기존 토큰 유효). 응답은 500이고 내부 정보가 없다.
 * 감사 저장소만 테스트용 spy로 바꿔 INSERT 직전에 실패시킨다(운영 코드 불변).
 */
class AdminRoleAtomicityIntegrationTest extends AdminApiTestSupport {

    @MockitoSpyBean
    private AdminAuditLogRepository audit;

    @Test
    void auditFailureRollsBackRoleAndTokenVersion() {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        Account other = admin("x7-other@example.com");
        Map<String, Object> targetBefore = state(target.id());
        Map<String, Object> otherBefore = state(other.id());
        doThrow(new IllegalStateException("simulated audit failure")).when(audit)
                .insert(any(), any(AdminAuditAction.class), anyString(), anyLong(), anyMap(), any());

        Res grant = changeRole(admin, target.id(), "ROLE_ADMIN");
        assertThat(grant.status()).isEqualTo(500);
        assertThat(grant.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(grant.body()).doesNotContain("simulated", "IllegalState", "admin_audit_logs");
        Res revoke = changeRole(admin, other.id(), "ROLE_USER");
        assertThat(revoke.status()).isEqualTo(500);

        assertThat(state(target.id())).isEqualTo(targetBefore);
        assertThat(state(other.id())).isEqualTo(otherBefore);
        assertThat(auditCount()).isZero();
        assertThat(adminCount()).isEqualTo(2);
        assertThat(tokenWorks(target.jwt())).isTrue();
        assertThat(tokenWorks(other.jwt())).isTrue();
    }
}
