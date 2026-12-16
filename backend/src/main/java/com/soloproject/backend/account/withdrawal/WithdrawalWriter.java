package com.soloproject.backend.account.withdrawal;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;
import com.soloproject.backend.admin.RoleChangeProcedure;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 회원 탈퇴의 쓰기 트랜잭션 (PY Y3, SPEC §11.4, AGENTS §2 "PY 회원 탈퇴 예외", 설계 §7.1). {@link WithdrawalService}와 다른 빈으로 두어
 * 트랜잭션 프록시를 거친다. BCrypt 비교는 호출자가 트랜잭션 밖에서 끝낸 뒤 부른다.
 * <ol>
 *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장)</li>
 *   <li>{@code pg_advisory_xact_lock(ROLE_CHANGE)} 배타 — 관리자 수 확인을 역할 변경·다른 탈퇴와 직렬화</li>
 *   <li>⓪ 그 사용자의 {@code import_batches}·{@code outbox_events}·{@code idempotency_keys} 행 {@code FOR UPDATE}(Relay·CSV 워커의 ⓪ → ①
 *       방향과 맞춘다. 각 테이블은 PK 순서)</li>
 *   <li>① {@code users} {@code FOR NO KEY UPDATE} (없으면 401). {@code users}에 {@code SELECT … FOR UPDATE}를 쓰지 않는다</li>
 *   <li>{@code token_version = ver}(아니면 401), 해시가 트랜잭션 밖에서 확인한 값과 같음(아니면 409), 관리자면 남는 관리자 수(0이면 409)</li>
 *   <li>커밋 후 지울 파일 이름 수집(업로드 원본, 프로필 사진)</li>
 *   <li>④ {@code ACCOUNT_WITHDRAWAL} 감사 INSERT → {@code DELETE FROM users}(정확히 1행이 아니면 롤백·500). 사용자 데이터는 기존 FK
 *       {@code ON DELETE CASCADE}·{@code SET NULL}로 함께 처리된다. 다른 사용자 데이터·전체 테이블을 지우는 문장은 없다</li>
 * </ol>
 * 어느 단계가 실패해도 전체가 롤백된다(사용자·데이터·감사 모두 그대로). 55P03은 바깥의 {@code AccountLockTimeout.run}이 503으로 바꾸고, 40P01은
 * 기존 {@code DeadlockRetry}가 새 트랜잭션으로 1회 재시도한다(재시도에서도 모든 확인을 다시 한다).
 */
@Service
public class WithdrawalWriter {

    static final String SOURCE_API = "API";
    static final DateTimeFormatter CREATED_AT_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** 커밋 후 지울 파일. 이름만 담는다(경로는 각 저장소가 저장 폴더 안에서만 만든다) */
    public record Result(List<String> uploadFiles, String profileImageKey) {
    }

    private record LockedUser(long tokenVersion, String passwordHash, String role, OffsetDateTime createdAt,
                              String profileImageKey) {
    }

    /** 테스트 전용 장애 주입·멈춤 지점 (운영에서는 항상 아무 일도 하지 않는다. ProfileImageStorage.Faults와 같은 방식) */
    interface Faults {
        Faults NONE = new Faults() { };

        /** 모든 확인을 마치고 감사 INSERT 직전 (감사 실패 재현) */
        default void beforeAudit(long userId) {
        }

        /** 감사 INSERT 뒤 DELETE 직전 (삭제 실패 재현) */
        default void beforeDelete(long userId) {
        }

        /** DELETE 뒤 커밋 직전 (커밋 전 경쟁·롤백 재현) */
        default void afterDelete(long userId) {
        }
    }

    private volatile Faults faults = Faults.NONE;

    private final JdbcTemplate jdbc;
    private final RoleChangeProcedure procedure;
    private final AdminAuditLogRepository audit;
    private final Clock clock;

    public WithdrawalWriter(JdbcTemplate jdbc, AdminAuditLogRepository audit, Clock clock) {
        this.jdbc = jdbc;
        this.procedure = new RoleChangeProcedure(jdbc);
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public Result withdraw(long userId, long tokenVersion, String verifiedHash, String requestId) {
        procedure.applyLockTimeout();
        procedure.lockRoleChange();
        // ⓪ 진행 중 작업 행 (그 사용자 행만, 테이블마다 PK 순서)
        List<String> uploadFiles = new ArrayList<>(jdbc.queryForList(
                "SELECT file_path FROM import_batches WHERE user_id = ? ORDER BY id FOR UPDATE", String.class, userId));
        jdbc.queryForList("SELECT id FROM outbox_events WHERE user_id = ? ORDER BY id FOR UPDATE", Long.class, userId);
        jdbc.queryForList("SELECT idem_key FROM idempotency_keys WHERE user_id = ? ORDER BY idem_key FOR UPDATE",
                String.class, userId);
        // ①
        LockedUser user = lockUser(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (user.tokenVersion() != tokenVersion) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        if (!user.passwordHash().equals(verifiedHash)) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        if (RoleChangeProcedure.ROLE_ADMIN.equals(user.role()) && procedure.countAdmins() - 1 < 1) {
            throw new ApiException(ErrorCode.LAST_ADMIN_REQUIRED, ErrorCode.LAST_ADMIN_WITHDRAWAL_MESSAGE);
        }
        // ④ 감사 → 삭제
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("source", SOURCE_API);
        detail.put("role", user.role());
        detail.put("userCreatedAt", formatCreatedAt(user.createdAt()));
        if (requestId != null) {   // 서버가 직접 만든 요청 ID만 온다(RequestIdFilter.serverGeneratedRequestId)
            detail.put("requestId", requestId);
        }
        faults.beforeAudit(userId);
        audit.insert(null, AdminAuditAction.ACCOUNT_WITHDRAWAL, AdminAuditLogRepository.TARGET_USER, userId, detail,
                clock.instant());
        faults.beforeDelete(userId);
        int deleted = jdbc.update("DELETE FROM users WHERE id = ?", userId);
        if (deleted != 1) {
            throw new IllegalStateException("withdrawal delete affected unexpected rows");
        }
        faults.afterDelete(userId);
        return new Result(List.copyOf(uploadFiles), user.profileImageKey());
    }

    void setFaults(Faults faults) {
        this.faults = faults == null ? Faults.NONE : faults;
    }

    private Optional<LockedUser> lockUser(long userId) {
        return jdbc.query("""
                SELECT token_version, password_hash, role, created_at, profile_image_key
                FROM users WHERE id = ? FOR NO KEY UPDATE
                """,
                (rs, n) -> new LockedUser(rs.getLong("token_version"), rs.getString("password_hash"), rs.getString("role"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("profile_image_key")),
                userId).stream().findFirst();
    }

    /** 가입 시각을 KST 초 단위 ISO 문자열로 (백업 복원 때 같은 계정인지 확인하는 용도, 설계 §8.5) */
    static String formatCreatedAt(OffsetDateTime createdAt) {
        ZoneOffset offset = TimeConfig.BUSINESS_ZONE.getRules().getOffset(createdAt.toInstant());
        return createdAt.withOffsetSameInstant(offset).truncatedTo(ChronoUnit.SECONDS).format(CREATED_AT_FORMAT);
    }
}
