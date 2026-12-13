package com.soloproject.backend.maintenance.dto;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET /api/v1/admin/maintenance-windows (API §9.4). 취소 포함, id 내림차순 커서 */
@Schema(description = "관리자 점검 안내 페이지")
public record AdminMaintenanceWindowPage(List<AdminMaintenanceWindowView> items, @Schema(nullable = true) String nextCursor,
                                         boolean hasNext) {
}
