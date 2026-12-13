package com.soloproject.backend.maintenance;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.maintenance.dto.MaintenanceView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

/** 공개 점검 안내 (API §9.4, PX X9 E6). 인증 불필요. 조회용 안내이며 실제 차단 여부는 GET /api/v1/service-status가 기준이다 */
@Tag(name = "점검 안내", description = "진행 중·예정 점검 안내 (API §9.4). 인증 불필요")
@RestController
public class MaintenanceController {

    private final AdminMaintenanceWindowService service;

    public MaintenanceController(AdminMaintenanceWindowService service) {
        this.service = service;
    }

    @Operation(summary = "점검 안내", description = "취소되지 않고 끝나지 않은 안내 전체. current: 진행 중, upcoming: 예정. 실제 점검 모드와 별개다")
    @ApiResponse(responseCode = "200", description = "current, upcoming")
    @GetMapping("/api/v1/maintenance")
    public MaintenanceView maintenance() {
        return service.publicView();
    }
}
