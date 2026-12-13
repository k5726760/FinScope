package com.soloproject.backend.maintenance;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.maintenance.dto.ServiceStatusView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * 공개 서비스 상태 조회 (API §9.4, SPEC §10.7, PX X9 E5). 인증 불필요(SecurityConfig에 이 GET만 공개). 점검 중·상태 조회 실패에도 200으로
 * {@code ON}·{@code OFF}·{@code UNKNOWN}을 구분한다. 점검 차단과 같은 캐시를 읽는다.
 */
@Tag(name = "서비스 상태", description = "현재 점검 모드 (API §9.4). 인증 불필요")
@RestController
public class ServiceStatusController {

    private final ServiceModeCache cache;

    public ServiceStatusController(ServiceModeCache cache) {
        this.cache = cache;
    }

    @Operation(summary = "서비스 상태",
            description = "mode ON·OFF·UNKNOWN(상태 조회 실패, OFF가 아님). message·expectedEndAt은 ON일 때만. checkedAt은 마지막 정상 조회 시각. "
                    + "캐시 3초, 조회 실패 시 마지막 정상값을 30초까지 사용")
    @ApiResponse(responseCode = "200", description = "mode, message, expectedEndAt, checkedAt")
    @GetMapping("/api/v1/service-status")
    public ServiceStatusView status() {
        ServiceModeStatus s = cache.current();
        boolean on = s.mode() == ServiceMode.ON;
        return new ServiceStatusView(s.mode().name(), on ? s.row().message() : null,
                on ? MaintenanceDisplay.time(s.row().expectedEndAt()) : null, MaintenanceDisplay.time(s.checkedAt()));
    }
}
