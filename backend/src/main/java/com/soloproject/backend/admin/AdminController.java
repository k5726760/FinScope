package com.soloproject.backend.admin;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.admin.dto.AdminList;
import com.soloproject.backend.admin.dto.AdminUserView;
import com.soloproject.backend.admin.dto.AuditLogPage;
import com.soloproject.backend.admin.dto.OpsSummary;
import com.soloproject.backend.admin.dto.RoleChangeRequest;
import com.soloproject.backend.admin.dto.RoleChangeResponse;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.RequestIdFilter;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * 관리자 API (API §9.3, SPEC §10.5, PX X7). 경로 전체가 {@code ROLE_ADMIN}(요청마다 읽은 현재 DB 역할)이어야 하고 아니면 403이다(SecurityConfig).
 * 행위자는 항상 인증 주체이고, 경로의 {@code userId}는 변경 대상 리소스 id다(AGENTS §5). 사용자 검색·목록, 다른 사용자의 금융 데이터 API는 없다.
 * 회원 한 명 확인(2026-12-26)은 권한 부여 전에 번호가 맞는지 보기 위한 것이다.
 */
@Tag(name = "관리자", description = "관리자 역할 변경·관리자 목록·감사 기록·운영 요약 (API §9.3). 모두 ROLE_ADMIN 필요")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class AdminController {

    private final AdminRoleService roles;
    private final AdminQueryService queries;
    private final AdminUserLookupService lookups;

    public AdminController(AdminRoleService roles, AdminQueryService queries, AdminUserLookupService lookups) {
        this.roles = roles;
        this.queries = queries;
        this.lookups = lookups;
    }

    @Operation(summary = "사용자 역할 변경",
            description = "같은 역할이면 changed=false이고 아무것도 바뀌지 않는다. 바뀌면 대상의 기존 토큰은 모두 무효(401)가 된다. "
                    + "자기 자신의 권한도 마지막 관리자가 아니면 회수할 수 있다")
    @ApiResponse(responseCode = "200", description = "userId, role, changed")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: role 형식 오류 / TARGET_EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자의 승격")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 인증 없음 또는 토큰 오류")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 대상 사용자가 없음")
    @ApiResponse(responseCode = "409", description = "LAST_ADMIN_REQUIRED: 마지막 관리자의 권한 회수")
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 잠금 대기 5초 초과(Retry-After: 5). 아무것도 바뀌지 않았다")
    @PutMapping("/api/v1/admin/users/{userId}/role")
    public RoleChangeResponse changeRole(@AuthenticationPrincipal Jwt jwt, @PathVariable long userId,
                                         @Valid @RequestBody RoleChangeRequest request, HttpServletRequest http) {
        return roles.changeRole(CurrentUser.id(jwt), userId, request.role(), RequestIdFilter.serverGeneratedRequestId(http).orElse(null));
    }

    @Operation(summary = "회원 한 명 확인(권한 부여 전)",
            description = "회원 번호·이메일·현재 권한·이메일 인증 상태만. 아무것도 바꾸지 않는다. 권한 부여 때의 조건은 역할 변경 API가 다시 확인한다")
    @ApiResponse(responseCode = "200", description = "userId, email, role, emailVerified (Cache-Control: no-store)")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 회원 번호 형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없는 회원 또는 탈퇴한 회원(구분하지 않음)")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 관리자별 15분 20회 초과(없는 회원 조회 포함, Retry-After)")
    @GetMapping("/api/v1/admin/users/{userId}")
    public ResponseEntity<AdminUserView> user(@AuthenticationPrincipal Jwt jwt, @PathVariable long userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(lookups.lookup(CurrentUser.id(jwt), userId));
    }

    @Operation(summary = "관리자 목록", description = "관리자의 userId·이메일·지정 시각만. 페이지 없음, userId 오름차순")
    @ApiResponse(responseCode = "200", description = "items")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/admins")
    public AdminList admins() {
        return queries.admins();
    }

    @Operation(summary = "관리자 감사 기록 (커서 페이지네이션)", description = "정렬: createdAt, id 내림차순")
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖·형식 오류, 잘못된 cursor")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/audit-logs")
    public AuditLogPage auditLogs(
            @Parameter(description = "페이지 크기 1~100", example = "50") @RequestParam(defaultValue = "50")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return queries.auditLogs(limit, cursor);
    }

    @Operation(summary = "운영 요약", description = "집계 5종만: 사용자 수, Outbox 상태별 건수, DEAD 건수, CSV 업로드 상태별 건수, 점검 상태(X9 전 OFF)")
    @ApiResponse(responseCode = "200", description = "userCount, outboxStatusCounts, deadCount, importStatusCounts, serviceMode")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/ops/summary")
    public OpsSummary summary() {
        return queries.summary();
    }
}
