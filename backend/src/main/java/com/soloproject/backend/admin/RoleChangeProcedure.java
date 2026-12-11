package com.soloproject.backend.admin;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;

import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.db.AdvisoryLockKeys;

/**
 * 역할을 바꾸는 모든 경로(역할 변경 API, 최초 관리자 지정 명령)가 쓰는 SQL 단계 (SPEC §10.5, AGENTS §2 PX 계정·역할 트랜잭션).
 * 모든 메서드는 호출자가 연 <b>한 트랜잭션 안에서</b> 다음 순서로 부른다:
 * <ol>
 *   <li>{@link #applyLockTimeout()} — 첫 문장 {@code SET LOCAL lock_timeout = '5s'}</li>
 *   <li>{@link #lockRoleChange()} — 트랜잭션 범위 advisory 잠금 {@link AdvisoryLockKeys#ROLE_CHANGE}</li>
 *   <li>{@link #lockTarget(long)} — ① 대상 users {@code FOR NO KEY UPDATE} (FOR UPDATE 금지: 승격 교착)</li>
 *   <li>행위자 재확인({@link #currentRole(long)}), 관리자 수({@link #countAdmins()})</li>
 *   <li>{@link #updateRoleAndTokenVersion(long, String)} — 역할과 {@code token_version + 1}을 한 문장으로</li>
 *   <li>④ 감사 INSERT ({@link AdminAuditLogRepository})</li>
 * </ol>
 * advisory 잠금 덕분에 역할 변경끼리는 한 번에 하나만 실행되므로, 잠금 뒤에 읽은 관리자 수·행위자 역할은 커밋까지 바뀌지 않는다.
 * ledger_version·analysis_version·Outbox는 건드리지 않는다. Spring 빈이 아니며 JdbcTemplate만 쓴다(명령은 Spring 없이 실행).
 */
public final class RoleChangeProcedure {

    public static final String ROLE_ADMIN = "ROLE_ADMIN";
    public static final String ROLE_USER = "ROLE_USER";

    /** 잠근 대상 사용자의 상태. 이메일 원문은 담지 않는다 */
    public record Target(long id, String role, boolean emailVerified, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;

    public RoleChangeProcedure(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void applyLockTimeout() {
        jdbc.execute(AccountLockTimeout.SET_LOCAL_SQL);
    }

    public void lockRoleChange() {
        jdbc.query("SELECT pg_advisory_xact_lock(?)", rs -> null, AdvisoryLockKeys.ROLE_CHANGE);
    }

    public Optional<Target> lockTarget(long userId) {
        List<Target> rows = jdbc.query(
                "SELECT id, role, email_verified_at, created_at FROM users WHERE id = ? FOR NO KEY UPDATE",
                (rs, n) -> new Target(rs.getLong("id"), rs.getString("role"), rs.getObject("email_verified_at") != null,
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                userId);
        return rows.stream().findFirst();
    }

    /** 행위자 역할 재확인: 잠그지 않는 일반 SELECT. 사용자가 없으면 빈 값 */
    public Optional<String> currentRole(long userId) {
        return jdbc.queryForList("SELECT role FROM users WHERE id = ?", String.class, userId).stream().findFirst();
    }

    public long countAdmins() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class);
        return n == null ? 0 : n;
    }

    public void updateRoleAndTokenVersion(long userId, String role) {
        int rows = jdbc.update("UPDATE users SET role = ?, token_version = token_version + 1 WHERE id = ?", role, userId);
        if (rows != 1) {
            throw new IllegalStateException("role update affected unexpected rows");
        }
    }
}
