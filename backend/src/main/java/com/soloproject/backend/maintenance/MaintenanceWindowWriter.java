package com.soloproject.backend.maintenance;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 점검 안내 변경의 짧은 쓰기 트랜잭션 (SPEC §10.7, PX X9 E1·E6). 순서: ROLE_CHANGE 공유 잠금 → 행위자 역할 재확인 → (수정·취소) 대상 행
 * {@code FOR NO KEY UPDATE} → 버전·상태 확인 → 변경 → 감사 INSERT. 점검 안내는 조회용이며 점검 모드·요청 차단에 영향이 없다.
 * <ul>
 *   <li>수정: 취소된 안내는 409 CONCURRENT_MODIFICATION(버전보다 먼저 확인하지 않는다: 버전 불일치도 409). 값이 같으면 no-op.</li>
 *   <li>취소: CANCELLED는 종료 상태. 이미 취소됐으면 200 no-op(버전·감사 그대로). If-Match는 no-op에도 확인한다.</li>
 *   <li>감사 detail: source·서버 생성 requestId·changedFields(이름만)·status·version. 제목·본문 원문은 넣지 않는다.</li>
 * </ul>
 */
@Service
public class MaintenanceWindowWriter {

    static final String TARGET_MAINTENANCE_WINDOW = "MAINTENANCE_WINDOW";

    private final AdminActorGuard actorGuard;
    private final MaintenanceWindowRepository repository;
    private final AdminAuditLogRepository audit;
    private final Clock clock;

    MaintenanceWindowWriter(AdminActorGuard actorGuard, MaintenanceWindowRepository repository, AdminAuditLogRepository audit, Clock clock) {
        this.actorGuard = actorGuard;
        this.repository = repository;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MaintenanceWindowRow create(long actorUserId, MaintenanceWindowInput in, String requestId) {
        actorGuard.lockAndRequireAdmin(actorUserId);
        Instant now = now();
        MaintenanceWindowRow saved = repository.insert(in, actorUserId, now);
        audit.insert(actorUserId, AdminAuditAction.MAINTENANCE_WINDOW_CREATE, TARGET_MAINTENANCE_WINDOW, saved.id(),
                detail(requestId, List.of("title", "body", "scheduledStartAt", "scheduledEndAt"), saved), now);
        return saved;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MaintenanceWindowRow update(long actorUserId, long id, long ifMatch, MaintenanceWindowInput in, String requestId) {
        actorGuard.lockAndRequireAdmin(actorUserId);
        MaintenanceWindowRow row = lockOrNotFound(id);
        if (row.version() != ifMatch || row.cancelled()) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        List<String> changed = in.changedFields(row);
        if (changed.isEmpty()) {
            return row;
        }
        Instant now = now();
        MaintenanceWindowRow next = new MaintenanceWindowRow(row.id(), in.title(), in.body(), in.scheduledStartAt(), in.scheduledEndAt(),
                row.status(), row.createdBy(), row.updatedBy(), row.createdAt(), row.updatedAt(), row.version());
        MaintenanceWindowRow saved = repository.update(next, row.version(), actorUserId, now);
        audit.insert(actorUserId, AdminAuditAction.MAINTENANCE_WINDOW_UPDATE, TARGET_MAINTENANCE_WINDOW, saved.id(),
                detail(requestId, changed, saved), now);
        return saved;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MaintenanceWindowRow cancel(long actorUserId, long id, long ifMatch, String requestId) {
        actorGuard.lockAndRequireAdmin(actorUserId);
        MaintenanceWindowRow row = lockOrNotFound(id);
        if (row.version() != ifMatch) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        if (row.cancelled()) {
            return row;
        }
        Instant now = now();
        MaintenanceWindowRow next = new MaintenanceWindowRow(row.id(), row.title(), row.body(), row.scheduledStartAt(),
                row.scheduledEndAt(), MaintenanceWindowRow.CANCELLED, row.createdBy(), row.updatedBy(), row.createdAt(), row.updatedAt(),
                row.version());
        MaintenanceWindowRow saved = repository.update(next, row.version(), actorUserId, now);
        audit.insert(actorUserId, AdminAuditAction.MAINTENANCE_WINDOW_CANCEL, TARGET_MAINTENANCE_WINDOW, saved.id(),
                detail(requestId, List.of("status"), saved), now);
        return saved;
    }

    private MaintenanceWindowRow lockOrNotFound(long id) {
        return repository.lock(id).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Map<String, Object> detail(String requestId, List<String> changed, MaintenanceWindowRow saved) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("source", ServiceModeWriter.SOURCE_API);
        if (requestId != null) {   // 서버가 직접 만든 요청 ID만 온다
            d.put("requestId", requestId);
        }
        d.put("changedFields", changed);
        d.put("status", saved.status());
        d.put("version", saved.version());
        return d;
    }
}
