package com.soloproject.backend.maintenance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.soloproject.backend.admin.RoleChangeProcedure;
import com.soloproject.backend.global.db.AdvisoryLockKeys;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 웹 관리자 점검 변경(점검 모드·점검 안내)의 첫 두 단계 (PX X9 E1, X8 D2와 같은 구조).
 * <ol>
 *   <li>{@code ROLE_CHANGE} advisory <b>공유</b> 잠금 — 역할 변경·최초 지정(배타)과 줄을 선다. 공유끼리는 막지 않는다. 공유 → 배타 승격 없음.</li>
 *   <li>행위자 역할 재확인 — 잠그지 않는 일반 SELECT. 호출하는 트랜잭션은 READ COMMITTED이므로 잠금을 얻은 뒤 시작한 문장은 그 전에 커밋된 회수를 본다.
 *       관리자가 아니면 403(전체 롤백).</li>
 * </ol>
 * users 행은 잠그지 않는다(감사·작성자 FK의 FOR KEY SHARE만).
 */
@Component
class AdminActorGuard {

    private final JdbcTemplate jdbc;

    AdminActorGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void lockAndRequireAdmin(long actorUserId) {
        jdbc.query("SELECT pg_advisory_xact_lock_shared(?)", rs -> null, AdvisoryLockKeys.ROLE_CHANGE);
        String role = jdbc.queryForList("SELECT role FROM users WHERE id = ?", String.class, actorUserId).stream().findFirst().orElse(null);
        if (!RoleChangeProcedure.ROLE_ADMIN.equals(role)) {
            throw new ApiException(ErrorCode.FORBIDDEN, ErrorCode.ADMIN_REQUIRED_MESSAGE);
        }
    }
}
