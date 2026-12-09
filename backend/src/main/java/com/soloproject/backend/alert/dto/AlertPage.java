package com.soloproject.backend.alert.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/** 알림 목록 페이지 (커서 페이지네이션, API §1.6·§6) */
@Schema(name = "AlertPage", description = "알림 목록 페이지 (커서 페이지네이션, API §1.6)")
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AlertPage(
        List<AlertView> items,
        @Schema(description = "다음 페이지 커서(불투명 base64url). 마지막 페이지면 null", nullable = true) String nextCursor,
        boolean hasNext) {
}
