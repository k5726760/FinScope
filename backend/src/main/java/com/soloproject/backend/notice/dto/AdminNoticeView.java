package com.soloproject.backend.notice.dto;

import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/** 관리자 공지 조회·변경 응답 (API §9.4). 시각은 KST 초 단위. 수정·게시·삭제 때 version을 ETag(If-Match)로 쓴다 */
@Schema(description = "관리자 공지")
public record AdminNoticeView(
        @Schema(example = "3") long id,
        String title,
        String body,
        @Schema(allowableValues = {"DRAFT", "PUBLISHED"}) String status,
        boolean pinned,
        @Schema(description = "가장 최근 게시 시각. 게시한 적이 없으면 null", nullable = true) OffsetDateTime publishedAt,
        @Schema(nullable = true) OffsetDateTime publishStartsAt,
        @Schema(nullable = true) OffsetDateTime publishEndsAt,
        @Schema(description = "작성자 id. 탈퇴하면 null", nullable = true) Long createdBy,
        @Schema(description = "마지막 수정자 id. 탈퇴하면 null", nullable = true) Long updatedBy,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        @Schema(example = "0") long version) {
}
