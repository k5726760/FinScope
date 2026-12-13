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
 * 웹 관리자 점검 모드 변경의 짧은 쓰기 트랜잭션 (SPEC §10.7, PX X9 E1·E2).
 * <p>
 * <b>잠금 순서 (E1, X8 D2와 같은 구조):</b> ① {@code ROLE_CHANGE} advisory <b>공유</b> 잠금 → ② 행위자 역할 재확인(READ COMMITTED 일반 SELECT,
 * 아니면 403·전체 롤백) → ③ service_mode 단일 행 {@code FOR NO KEY UPDATE}(변경 직렬화) → ④ 버전 확인 → ⑤ 변경 → ⑥ 감사 INSERT → 커밋.
 * users 행 잠금·NOTICE_PIN·lock_timeout·503·자동 재시도는 없다(교착만 기존 DeadlockRetry).
 * <p>
 * 같은 값이면 no-op(버전·시각·감사 변화 없음, If-Match는 그대로 확인). 실제 변경의 감사 action은 결과 상태 기준(ON이면 SERVICE_MODE_ON, 문구·종료
 * 예정만 바뀌어도 같음). detail은 source·서버 생성 requestId·fromEnabled·toEnabled·changedFields(이름만)·version이고 문구 원문은 넣지 않는다.
 * 커밋된 뒤에만 같은 인스턴스의 상태 캐시에 반영한다.
 */
@Service
public class ServiceModeWriter {

    static final String SOURCE_API = "API";
    static final String TARGET_SERVICE_MODE = "SERVICE_MODE";

    private final AdminActorGuard actorGuard;
    private final ServiceModeRepository repository;
    private final AdminAuditLogRepository audit;
    private final ServiceModeCache cache;
    private final Clock clock;

    ServiceModeWriter(AdminActorGuard actorGuard, ServiceModeRepository repository, AdminAuditLogRepository audit,
                      ServiceModeCache cache, Clock clock) {
        this.actorGuard = actorGuard;
        this.repository = repository;
        this.audit = audit;
        this.cache = cache;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ServiceModeRow update(long actorUserId, long ifMatch, ServiceModeInput in, String requestId) {
        actorGuard.lockAndRequireAdmin(actorUserId);
        ServiceModeRow row = repository.lock().orElseThrow(() -> new IllegalStateException("service_mode row is missing"));
        if (row.version() != ifMatch) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        List<String> changed = in.changedFields(row);
        if (changed.isEmpty()) {
            return row;
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ServiceModeRow saved = repository.update(in.enabled(), in.message(), in.expectedEndAt(), actorUserId, now, row.version());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("source", SOURCE_API);
        if (requestId != null) {   // 서버가 직접 만든 요청 ID만 온다(RequestIdFilter.serverGeneratedRequestId)
            detail.put("requestId", requestId);
        }
        detail.put("fromEnabled", row.enabled());
        detail.put("toEnabled", saved.enabled());
        detail.put("changedFields", changed);
        detail.put("version", saved.version());
        audit.insert(actorUserId, saved.enabled() ? AdminAuditAction.SERVICE_MODE_ON : AdminAuditAction.SERVICE_MODE_OFF,
                TARGET_SERVICE_MODE, ServiceModeRepository.ROW_ID, detail, now);
        cache.offerAfterCommit(saved);
        return saved;
    }
}
