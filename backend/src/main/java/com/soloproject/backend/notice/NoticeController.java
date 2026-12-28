package com.soloproject.backend.notice;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.notice.dto.NoticePage;
import com.soloproject.backend.notice.dto.NoticeView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * 공개 공지 조회 (API §9.4, SPEC §10.6, PX X8). 로그인 없이 조회한다(SecurityConfig에 이 두 GET 경로만 공개). 노출 조건 밖이면 404.
 * title·body는 일반 텍스트다: 화면은 HTML로 해석하지 않고 이스케이프해 표시한다(v-html 금지).
 */
@Tag(name = "공지사항", description = "공개 공지 목록·상세 (API §9.4). 인증 불필요")
@RestController
public class NoticeController {

    private final NoticeQueryService queries;

    public NoticeController(NoticeQueryService queries) {
        this.queries = queries;
    }

    @Operation(summary = "공지 목록 (커서 페이지네이션)",
            description = "첫 페이지(cursor 없음)에만 고정 공지 배열(최대 5개)이 있고 그 밖 페이지는 빈 배열. 일반 목록은 고정이 아닌 공지만 "
                    + "(sortAt, id) 내림차순. 스냅샷 일관성이 없으므로 id로 중복을 지운다")
    @ApiResponse(responseCode = "200", description = "pinned, items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖·형식 오류, 잘못된 cursor")
    @GetMapping("/api/v1/notices")
    public NoticePage list(
            @Parameter(description = "페이지 크기 1~100", example = "50") @RequestParam(defaultValue = "50")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return queries.publicPage(limit, cursor);
    }

    @Operation(summary = "공지 상세", description = "게시 중이고 공개 기간(시작 포함·종료 제외) 안인 공지만. 초안·삭제·기간 밖은 404")
    @ApiResponse(responseCode = "200", description = "공지")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: id 형식 오류")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·초안·삭제됨·공개 기간 밖")
    @GetMapping("/api/v1/notices/{id}")
    public NoticeView detail(@PathVariable long id) {
        return queries.publicDetail(id);
    }
}
