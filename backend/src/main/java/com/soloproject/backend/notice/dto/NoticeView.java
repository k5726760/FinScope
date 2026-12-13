package com.soloproject.backend.notice.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET /api/v1/notices/{id} 와 공개 목록의 한 항목 (API §9.4). 시각은 KST 초 단위 */
@Schema(description = "공개 공지. title·body는 일반 텍스트이므로 화면에서 HTML로 해석하지 않고 이스케이프해 표시한다")
public record NoticeView(
        @Schema(example = "3") long id,
        String title,
        String body,
        boolean pinned,
        @Schema(description = "가장 최근 게시 시각") OffsetDateTime publishedAt,
        @Schema(nullable = true) OffsetDateTime publishStartsAt,
        @Schema(nullable = true) OffsetDateTime publishEndsAt,
        OffsetDateTime updatedAt) {
}
