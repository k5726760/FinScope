package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * POST·PUT /api/v1/admin/maintenance-windows (API §9.4, PX X9). PUT은 모든 필드를 이 값으로 교체한다. 알 수 없는 필드는 400(엄격 DTO, WebConfig).
 * 검증은 {@code MaintenanceWindowInput}이 한다. 점검 안내는 조회용이며 예약 시각에 점검 모드를 자동으로 바꾸지 않는다.
 */
@Schema(description = "점검 안내 등록·수정 요청. 제목·본문은 일반 텍스트(HTML을 해석하지 않는다)")
public record MaintenanceWindowRequest(
        @Schema(description = "제목 1~100자(유니코드 코드 포인트). 공백만으로는 안 된다", example = "정기 점검 안내") String title,
        @Schema(description = "본문 1~2,000자(유니코드 코드 포인트). 공백만으로는 안 된다", example = "점검 시간 동안 일부 기능을 쓸 수 없습니다.") String body,
        @Schema(description = "점검 시작 예정(오프셋 포함 ISO-8601, 초 미만 버림)", example = "2026-12-20T02:00:00+09:00") OffsetDateTime scheduledStartAt,
        @Schema(description = "점검 종료 예정. 시작보다 뒤여야 한다", example = "2026-12-20T04:00:00+09:00") OffsetDateTime scheduledEndAt) {
}
