package com.soloproject.backend.admin;

import org.springframework.stereotype.Service;

import com.soloproject.backend.admin.dto.RoleChangeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;

/**
 * 역할 변경 API 조율 (SPEC §10.5·§10.8). 트랜잭션 밖에서 {@link AccountLockTimeout#run}으로 쓰기 트랜잭션을 감싼다:
 * 잠금 대기 초과(55P03)는 전체 롤백 뒤 {@code 503 RESOURCE_BUSY}({@code Retry-After: 5})이고 업무 재시도는 하지 않는다.
 * 교착(40P01)만 기존 규칙대로 새 트랜잭션으로 1회 재시도한다(재시도에서도 모든 조건을 다시 확인한다).
 */
@Service
public class AdminRoleService {

    private final AdminRoleWriter writer;
    private final AccountLockTimeout lockTimeout;

    public AdminRoleService(AdminRoleWriter writer, AccountLockTimeout lockTimeout) {
        this.writer = writer;
        this.lockTimeout = lockTimeout;
    }

    public RoleChangeResponse changeRole(long actorUserId, long targetUserId, String newRole, String requestId) {
        return lockTimeout.run("admin-role-change", () -> writer.change(actorUserId, targetUserId, newRole, requestId));
    }
}
