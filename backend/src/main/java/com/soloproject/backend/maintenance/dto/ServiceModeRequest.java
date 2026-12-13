package com.soloproject.backend.maintenance.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * PUT /api/v1/admin/service-mode (API §9.4, PX X9). 전체 교체. 알 수 없는 필드는 400(엄격 DTO, WebConfig).
 * 검증은 {@code ServiceModeInput}이 한다.
 */
@Schema(description = "점검 모드 변경 요청 (전체 교체). 문구는 일반 텍스트(HTML을 해석하지 않는다)")
public record ServiceModeRequest(
        @Schema(description = "점검 모드. true면 차단 대상 API가 503", example = "true") Boolean enabled,
        @Schema(description = "점검 안내 문구. null 허용, 값이 있으면 1~500자(유니코드 코드 포인트)", nullable = true,
                example = "서비스 점검 중입니다.") String message,
        @Schema(description = "종료 예정 시각(오프셋 포함 ISO-8601, 초 미만 버림). 과거 값도 허용(자동 해제 없음)", nullable = true,
                example = "2026-12-14T06:00:00+09:00") OffsetDateTime expectedEndAt) {
}
