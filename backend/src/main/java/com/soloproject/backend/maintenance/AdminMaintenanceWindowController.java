package com.soloproject.backend.maintenance;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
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
import com.soloproject.backend.maintenance.dto.AdminMaintenanceWindowPage;
import com.soloproject.backend.maintenance.dto.AdminMaintenanceWindowView;
import com.soloproject.backend.maintenance.dto.MaintenanceWindowRequest;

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
 * 관리자 점검 안내 API (API §9.4, SPEC §10.7, PX X9 E6). {@code ROLE_ADMIN} 필요. 점검 안내는 조회용이며 점검 모드·요청 차단과 무관하다.
 * 수정·취소는 If-Match 필수(없으면 400, 다르면 409). 취소된 안내는 수정할 수 없고(409) 다시 취소하면 200 no-op이다. 삭제 API는 없다.
 */
@Tag(name = "관리자 점검 안내", description = "점검 안내 등록·수정·취소 (API §9.4). 모두 ROLE_ADMIN 필요")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class AdminMaintenanceWindowController {

    static final String IF_MATCH_REQUIRED = "필수. 이 점검 안내를 조회한 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"3\"이면 \"3\"). 없으면 400, 버전이 다르면 409";
    private static final String ETAG_DESCRIPTION = "점검 안내 버전. 수정·취소 시 If-Match에 그대로 보낸다";

    private final AdminMaintenanceWindowService service;

    public AdminMaintenanceWindowController(AdminMaintenanceWindowService service) {
        this.service = service;
    }

    private static String requestId(HttpServletRequest http) {
        return RequestIdFilter.serverGeneratedRequestId(http).orElse(null);
    }

    private static ResponseEntity<AdminMaintenanceWindowView> withEtag(HttpStatus status, MaintenanceWindowRow row) {
        return ResponseEntity.status(status).header(HttpHeaders.ETAG, EntityTags.format(row.version()))
                .body(AdminMaintenanceWindowService.adminItem(row));
    }

    @Operation(summary = "관리자 점검 안내 목록 (커서 페이지네이션)", description = "취소·종료된 안내 포함. id 내림차순")
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖·형식 오류, 잘못된 cursor")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/maintenance-windows")
    public AdminMaintenanceWindowPage list(
            @Parameter(description = "페이지 크기 1~100", example = "20") @RequestParam(defaultValue = "20")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return service.page(cursor, limit);
    }

    @Operation(summary = "점검 안내 등록", description = "상태 SCHEDULED로 만든다. 예약 시각에 점검 모드를 자동으로 바꾸지 않는다")
    @ApiResponse(responseCode = "201", description = "등록됨",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"0\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 제목·본문 누락·공백·길이·문자, 시각 누락·순서·범위, 알 수 없는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @PostMapping("/api/v1/admin/maintenance-windows")
    public ResponseEntity<AdminMaintenanceWindowView> create(@AuthenticationPrincipal Jwt jwt, @RequestBody MaintenanceWindowRequest request,
                                                             HttpServletRequest http) {
        return withEtag(HttpStatus.CREATED, service.create(CurrentUser.id(jwt), request, requestId(http)));
    }

    @Operation(summary = "관리자 점검 안내 상세", description = "취소된 안내 포함")
    @ApiResponse(responseCode = "200", description = "점검 안내",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: id 형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음")
    @GetMapping("/api/v1/admin/maintenance-windows/{id}")
    public ResponseEntity<AdminMaintenanceWindowView> detail(@PathVariable long id) {
        return withEtag(HttpStatus.OK, service.find(id));
    }

    @Operation(summary = "점검 안내 수정 (전체 교체)",
            description = "제목·본문·시작·종료 예정을 모두 이 값으로 바꾼다. 값이 모두 같으면 변경 없음(버전·감사 그대로). 취소된 안내는 409")
    @ApiResponse(responseCode = "200", description = "수정됨(또는 변경 없음)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"2\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락, 잘못된 필드 값, 알 수 없는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치 또는 취소된 안내")
    @PutMapping("/api/v1/admin/maintenance-windows/{id}")
    public ResponseEntity<AdminMaintenanceWindowView> update(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                                             @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                             @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                             @RequestBody MaintenanceWindowRequest request, HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        return withEtag(HttpStatus.OK, service.update(CurrentUser.id(jwt), id, version, request, requestId(http)));
    }

    @Operation(summary = "점검 안내 취소", description = "CANCELLED로 바꾼다(되돌릴 수 없다). 이미 취소된 안내는 변경 없음(200, 버전·감사 그대로). If-Match 필수")
    @ApiResponse(responseCode = "200", description = "취소됨(또는 이미 취소됨)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"3\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치")
    @PostMapping("/api/v1/admin/maintenance-windows/{id}/cancel")
    public ResponseEntity<AdminMaintenanceWindowView> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                                             @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                             @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                             HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        return withEtag(HttpStatus.OK, service.cancel(CurrentUser.id(jwt), id, version, requestId(http)));
    }
}
