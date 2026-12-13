package com.soloproject.backend.notice.dto;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/** GET /api/v1/admin/notices (API §9.4). 초안·게시·기간 밖 공지 포함, 소프트 삭제 제외, id 내림차순 커서 */
@Schema(description = "관리자 공지 페이지")
public record AdminNoticePage(List<AdminNoticeView> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {
}
