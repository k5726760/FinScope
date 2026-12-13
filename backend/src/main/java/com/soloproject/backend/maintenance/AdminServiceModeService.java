package com.soloproject.backend.maintenance;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;

/**
 * 관리자 점검 모드 조회·변경 (API §9.4, PX X9). 조회·변경 모두 DB를 직접 읽는다(상태 캐시의 조회 성공 여부와 무관하게 해제할 수 있다).
 * 입력 검증은 트랜잭션 전에 하고, 쓰기 트랜잭션은 트랜잭션 밖에서 {@link DeadlockRetry}로 감싼다(40P01만 1회 재시도, AGENTS §2).
 */
@Service
public class AdminServiceModeService {

    private final ServiceModeRepository repository;
    private final ServiceModeWriter writer;
    private final DeadlockRetry deadlockRetry;

    AdminServiceModeService(ServiceModeRepository repository, ServiceModeWriter writer, DeadlockRetry deadlockRetry) {
        this.repository = repository;
        this.writer = writer;
        this.deadlockRetry = deadlockRetry;
    }

    /** 행이 없으면 설계 오류(운영 코드는 행을 만들지 않는다): 500 */
    @Transactional(readOnly = true)
    public ServiceModeRow current() {
        return repository.find().orElseThrow(() -> new IllegalStateException("service_mode row is missing"));
    }

    public ServiceModeRow update(long actorUserId, long ifMatch, ServiceModeRequest request, String requestId) {
        ServiceModeInput in = ServiceModeInput.from(request);
        return deadlockRetry.run("service-mode-update", () -> writer.update(actorUserId, ifMatch, in, requestId));
    }
}
