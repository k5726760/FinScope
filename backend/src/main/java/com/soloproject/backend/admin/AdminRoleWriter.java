package com.soloproject.backend.admin;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.admin.dto.RoleChangeResponse;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 역할 변경 API의 짧은 쓰기 트랜잭션 (SPEC §10.5, AGENTS §2 PX 계정·역할 트랜잭션). {@link AdminRoleService}와 다른 빈으로 두어 트랜잭션 프록시를
 * 거친다. 순서: lock_timeout → advisory {@code ROLE_CHANGE} → ① 대상 users {@code FOR NO KEY UPDATE}(없으면 404) → 행위자 역할 재확인(아니면 403)
 * → 같은 역할이면 no-op → 승격이면 대상 이메일 인증(아니면 400) → 회수이면 남는 관리자 수(0이면 409) → 역할 + {@code token_version + 1} → ④ 감사.
 * 어느 단계가 실패해도 전체 롤백된다(역할·token_version·감사 기록 모두 그대로).
 */
@Service
public class AdminRoleWriter {

    static final String SOURCE_API = "API";

    private final RoleChangeProcedure procedure;
    private final AdminAuditLogRepository audit;
    private final Clock clock;

    public AdminRoleWriter(JdbcTemplate jdbc, AdminAuditLogRepository audit, Clock clock) {
        this.procedure = new RoleChangeProcedure(jdbc);
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public RoleChangeResponse change(long actorUserId, long targetUserId, String newRole, String requestId) {
        procedure.applyLockTimeout();
        procedure.lockRoleChange();
        RoleChangeProcedure.Target target = procedure.lockTarget(targetUserId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, AdminUserLookupService.USER_NOT_FOUND_MESSAGE));
        // 인증 필터가 요청 시작 때 읽은 역할은 잠금 대기 중 회수됐을 수 있다: 잠금 뒤 다시 읽는다
        String actorRole = procedure.currentRole(actorUserId).orElse(null);
        if (!RoleChangeProcedure.ROLE_ADMIN.equals(actorRole)) {
            throw new ApiException(ErrorCode.FORBIDDEN, ErrorCode.ADMIN_REQUIRED_MESSAGE);
        }
        if (target.role().equals(newRole)) {
            return new RoleChangeResponse(targetUserId, newRole, false);
        }
        AdminAuditAction action;
        if (RoleChangeProcedure.ROLE_ADMIN.equals(newRole)) {
            if (!target.emailVerified()) {
                throw new ApiException(ErrorCode.TARGET_EMAIL_NOT_VERIFIED);
            }
            action = AdminAuditAction.ROLE_GRANT;
        } else {
            if (procedure.countAdmins() - 1 < 1) {
                throw new ApiException(ErrorCode.LAST_ADMIN_REQUIRED);
            }
            action = AdminAuditAction.ROLE_REVOKE;
        }
        procedure.updateRoleAndTokenVersion(targetUserId, newRole);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("fromRole", target.role());
        detail.put("toRole", newRole);
        detail.put("source", SOURCE_API);
        if (requestId != null) {   // 서버가 직접 만든 요청 ID만 온다(AdminController, RequestIdFilter.serverGeneratedRequestId)
            detail.put("requestId", requestId);
        }
        audit.insert(actorUserId, action, AdminAuditLogRepository.TARGET_USER, targetUserId, detail, clock.instant());
        return new RoleChangeResponse(targetUserId, newRole, true);
    }
}
