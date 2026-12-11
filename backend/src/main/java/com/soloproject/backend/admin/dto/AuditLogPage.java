package com.soloproject.backend.admin.dto;

import java.time.OffsetDateTime;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;

/** GET /api/v1/admin/audit-logs (API §9.3). 정렬 (createdAt, id) 내림차순 */
@Schema(description = "관리자 감사 기록 페이지")
public record AuditLogPage(List<Item> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {

    @Schema(description = "감사 기록")
    public record Item(
            @Schema(example = "7") long id,
            @Schema(description = "행위자. 최초 관리자 지정 명령은 null", nullable = true) Long actorUserId,
            @Schema(example = "ROLE_GRANT") String action,
            @Schema(example = "USER") String targetType,
            @Schema(nullable = true, example = "42") Long targetId,
            @Schema(type = "object", nullable = true, description = "바뀐 값 요약(금액·비밀번호·토큰·이메일 원문 없음)") JsonNode detail,
            @Schema(description = "기록 시각(KST, 초 단위)") OffsetDateTime createdAt) {
    }
}
