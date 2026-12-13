package com.soloproject.backend.maintenance.dto;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * GET /api/v1/maintenance (API §9.4, SPEC §10.7). 취소되지 않고 끝나지 않은 안내 전체. {@code current}: 시작 ≤ 지금 &lt; 종료,
 * {@code upcoming}: 지금 &lt; 시작. 각각 시작 시각·id 오름차순. 실제 차단 여부는 서비스 상태(GET /api/v1/service-status)가 기준이다.
 */
@Schema(description = "점검 안내 (진행 중·예정)")
public record MaintenanceView(List<MaintenanceWindowView> current, List<MaintenanceWindowView> upcoming) {
}
