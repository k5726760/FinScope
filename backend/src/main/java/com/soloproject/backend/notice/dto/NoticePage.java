package com.soloproject.backend.notice.dto;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET /api/v1/notices (API §9.4). pinned는 첫 페이지(cursor 없음)에만 채워지고 그 밖 페이지는 빈 배열이다 */
@Schema(description = "공개 공지 페이지. 일반 목록은 (sortAt, id) 내림차순이며 스냅샷 일관성이 없으므로 id로 중복을 지운다")
public record NoticePage(List<NoticeView> pinned, List<NoticeView> items, @Schema(nullable = true) String nextCursor,
                         boolean hasNext) {
}
