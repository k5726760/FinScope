package com.soloproject.backend.maintenance;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.maintenance.dto.AdminMaintenanceWindowPage;
import com.soloproject.backend.maintenance.dto.AdminMaintenanceWindowView;
import com.soloproject.backend.maintenance.dto.MaintenanceView;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowView;

import tools.jackson.databind.json.JsonMapper;

/**
 * 점검 안내 조회·변경 (API §9.4, SPEC §10.7, PX X9 E6). 입력 검증은 트랜잭션 전에 하고, 쓰기 트랜잭션은 트랜잭션 밖에서 {@link DeadlockRetry}로
 * 감싼다. 예약 시각에 점검 모드를 자동으로 바꾸지 않고 삭제 API는 없다.
 */
@Service
public class AdminMaintenanceWindowService {

    static final int DEFAULT_SIZE = 20;
    static final int MAX_SIZE = 100;

    private final MaintenanceWindowRepository repository;
    private final MaintenanceWindowWriter writer;
    private final DeadlockRetry deadlockRetry;
    private final JsonMapper json;
    private final Clock clock;

    AdminMaintenanceWindowService(MaintenanceWindowRepository repository, MaintenanceWindowWriter writer, DeadlockRetry deadlockRetry,
                                  JsonMapper json, Clock clock) {
        this.repository = repository;
        this.writer = writer;
        this.deadlockRetry = deadlockRetry;
        this.json = json;
        this.clock = clock;
    }

    /** 공개: 취소·종료된 안내 제외. 시작 ≤ 지금 &lt; 종료면 current, 지금 &lt; 시작이면 upcoming */
    @Transactional(readOnly = true)
    public MaintenanceView publicView() {
        Instant now = clock.instant();
        List<MaintenanceWindowRow> rows = repository.notEnded(now);
        List<MaintenanceWindowView> current = rows.stream().filter(r -> !r.scheduledStartAt().isAfter(now))
                .map(AdminMaintenanceWindowService::publicItem).toList();
        List<MaintenanceWindowView> upcoming = rows.stream().filter(r -> r.scheduledStartAt().isAfter(now))
                .map(AdminMaintenanceWindowService::publicItem).toList();
        return new MaintenanceView(current, upcoming);
    }

    @Transactional(readOnly = true)
    public AdminMaintenanceWindowPage page(String cursor, int size) {
        Long after = MaintenanceWindowCursor.decode(json, cursor);
        List<MaintenanceWindowRow> rows = repository.adminPage(after, size + 1);
        boolean hasNext = rows.size() > size;
        List<MaintenanceWindowRow> items = hasNext ? rows.subList(0, size) : rows;
        String next = hasNext ? MaintenanceWindowCursor.encode(json, items.getLast().id()) : null;
        return new AdminMaintenanceWindowPage(items.stream().map(AdminMaintenanceWindowService::adminItem).toList(), next, hasNext);
    }

    @Transactional(readOnly = true)
    public MaintenanceWindowRow find(long id) {
        return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    public MaintenanceWindowRow create(long actorUserId, MaintenanceWindowRequest request, String requestId) {
        MaintenanceWindowInput in = MaintenanceWindowInput.from(request);
        return deadlockRetry.run("maintenance-window-create", () -> writer.create(actorUserId, in, requestId));
    }

    public MaintenanceWindowRow update(long actorUserId, long id, long ifMatch, MaintenanceWindowRequest request, String requestId) {
        MaintenanceWindowInput in = MaintenanceWindowInput.from(request);
        return deadlockRetry.run("maintenance-window-update", () -> writer.update(actorUserId, id, ifMatch, in, requestId));
    }

    public MaintenanceWindowRow cancel(long actorUserId, long id, long ifMatch, String requestId) {
        return deadlockRetry.run("maintenance-window-cancel", () -> writer.cancel(actorUserId, id, ifMatch, requestId));
    }

    static AdminMaintenanceWindowView adminItem(MaintenanceWindowRow r) {
        return new AdminMaintenanceWindowView(r.id(), r.title(), r.body(), MaintenanceDisplay.time(r.scheduledStartAt()),
                MaintenanceDisplay.time(r.scheduledEndAt()), r.status(), r.createdBy(), r.updatedBy(), MaintenanceDisplay.time(r.createdAt()),
                MaintenanceDisplay.time(r.updatedAt()), r.version());
    }

    private static MaintenanceWindowView publicItem(MaintenanceWindowRow r) {
        return new MaintenanceWindowView(r.id(), r.title(), r.body(), MaintenanceDisplay.time(r.scheduledStartAt()),
                MaintenanceDisplay.time(r.scheduledEndAt()));
    }
}
