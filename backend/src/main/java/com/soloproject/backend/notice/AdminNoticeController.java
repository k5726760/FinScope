package com.soloproject.backend.notice;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.global.web.RequestIdFilter;
import com.soloproject.backend.notice.dto.AdminNoticePage;
import com.soloproject.backend.notice.dto.AdminNoticeView;
import com.soloproject.backend.notice.dto.NoticeRequest;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * 관리자 공지 API (API §9.4, SPEC §10.6, PX X8). 경로 전체가 {@code ROLE_ADMIN}(요청마다 읽은 현재 DB 역할)이어야 하고 아니면 403이다(SecurityConfig).
 * 변경 트랜잭션은 잠금 뒤 행위자 역할을 다시 확인한다(D2). 수정·삭제·게시·게시 취소는 If-Match 필수(없으면 400, 다르면 409).
 * 생성에 Idempotency-Key는 받지 않는다. 감사 requestId는 서버가 만든 요청 ID일 때만 남긴다.
 */
@Tag(name = "관리자 공지", description = "공지 작성·수정·게시·게시 취소·삭제 (API §9.4). 모두 ROLE_ADMIN 필요")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class AdminNoticeController {

    static final String IF_MATCH_REQUIRED = "필수. 이 공지를 조회한 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"3\"이면 \"3\"). 없으면 400, 버전이 다르면 409";
    private static final String ETAG_DESCRIPTION = "리소스 버전. 수정·게시·삭제 시 If-Match에 그대로 보낸다";

    private final AdminNoticeService service;
    private final NoticeQueryService queries;

    public AdminNoticeController(AdminNoticeService service, NoticeQueryService queries) {
        this.service = service;
        this.queries = queries;
    }

    private static String requestId(HttpServletRequest http) {
        return RequestIdFilter.serverGeneratedRequestId(http).orElse(null);
    }

    private static ResponseEntity<AdminNoticeView> withEtag(HttpStatus status, AdminNoticeView view) {
        return ResponseEntity.status(status).header(HttpHeaders.ETAG, EntityTags.format(view.version())).body(view);
    }

    @Operation(summary = "관리자 공지 목록 (커서 페이지네이션)", description = "초안·게시·기간 밖 공지 포함, 소프트 삭제 제외. id 내림차순")
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖·형식 오류, 잘못된 cursor")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/notices")
    public AdminNoticePage list(
            @Parameter(description = "페이지 크기 1~100", example = "50") @RequestParam(defaultValue = "50")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return queries.adminPage(limit, cursor);
    }

    @Operation(summary = "공지 작성", description = "상태 DRAFT로 만든다. 고정 여부와 관계없이 허용(게시할 때 고정 개수를 검사)")
    @ApiResponse(responseCode = "201", description = "작성됨",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"0\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 제목·본문 누락·공백·길이, 기간 순서, 알 수 없는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @PostMapping("/api/v1/admin/notices")
    public ResponseEntity<AdminNoticeView> create(@AuthenticationPrincipal Jwt jwt, @RequestBody NoticeRequest request,
                                                  HttpServletRequest http) {
        return withEtag(HttpStatus.CREATED, service.create(CurrentUser.id(jwt), request, requestId(http)));
    }

    @Operation(summary = "관리자 공지 상세", description = "초안·기간 밖 포함. 소프트 삭제된 공지는 404")
    @ApiResponse(responseCode = "200", description = "공지",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: id 형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨")
    @GetMapping("/api/v1/admin/notices/{id}")
    public ResponseEntity<AdminNoticeView> detail(@PathVariable long id) {
        return withEtag(HttpStatus.OK, queries.adminDetail(id));
    }

    @Operation(summary = "공지 수정 (전체 교체)",
            description = "제목·본문·고정·노출 기간을 모두 이 값으로 바꾼다. 값이 모두 같으면 변경 없음(버전·감사 그대로). "
                    + "게시 중 공지를 고정으로 바꿔 게시 중 고정이 6개가 되면 409")
    @ApiResponse(responseCode = "200", description = "수정됨(또는 변경 없음)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"2\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락, 잘못된 필드 값, 알 수 없는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치 / NOTICE_PIN_LIMIT_EXCEEDED: 게시 중 고정 5개 초과")
    @PutMapping("/api/v1/admin/notices/{id}")
    public ResponseEntity<AdminNoticeView> update(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                                  @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                  @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                  @RequestBody NoticeRequest request, HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        return withEtag(HttpStatus.OK, service.update(CurrentUser.id(jwt), id, version, request, requestId(http)));
    }

    @Operation(summary = "공지 삭제 (소프트 삭제)", description = "이미 삭제된 공지도 204(멱등, 버전과 관계없음). If-Match 필수")
    @ApiResponse(responseCode = "204", description = "삭제됨 또는 이미 삭제됨")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치")
    @DeleteMapping("/api/v1/admin/notices/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                       @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                       @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                       HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        service.delete(CurrentUser.id(jwt), id, version, requestId(http));
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "공지 게시", description = "이미 게시 중이면 변경 없음. 게시할 때마다 게시 시각을 지금으로 갱신. "
            + "고정 공지 게시로 게시 중 고정이 6개가 되면 409")
    @ApiResponse(responseCode = "200", description = "게시됨(또는 변경 없음)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"2\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치 / NOTICE_PIN_LIMIT_EXCEEDED: 게시 중 고정 5개 초과")
    @PostMapping("/api/v1/admin/notices/{id}/publish")
    public ResponseEntity<AdminNoticeView> publish(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                                   @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                   @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                   HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        return withEtag(HttpStatus.OK, service.publish(CurrentUser.id(jwt), id, version, requestId(http)));
    }

    @Operation(summary = "공지 게시 취소", description = "초안으로 돌린다. 이미 초안이면 변경 없음")
    @ApiResponse(responseCode = "200", description = "게시 취소됨(또는 변경 없음)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"3\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치")
    @PostMapping("/api/v1/admin/notices/{id}/unpublish")
    public ResponseEntity<AdminNoticeView> unpublish(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                                     @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                     @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                     HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        return withEtag(HttpStatus.OK, service.unpublish(CurrentUser.id(jwt), id, version, requestId(http)));
    }
}
