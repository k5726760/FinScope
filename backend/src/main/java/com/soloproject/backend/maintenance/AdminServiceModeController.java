package com.soloproject.backend.maintenance;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.global.web.RequestIdFilter;
import com.soloproject.backend.maintenance.dto.ServiceModeRequest;
import com.soloproject.backend.maintenance.dto.ServiceModeView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 관리자 점검 모드 API (API §9.4, SPEC §10.7, PX X9). {@code ROLE_ADMIN}(요청마다 읽은 현재 DB 역할) 필요. 점검 중(ON·UNKNOWN)에도 차단하지
 * 않으며 인증·권한 검사는 그대로다. 변경 트랜잭션은 잠금 뒤 행위자 역할을 다시 확인한다(E1).
 */
@Tag(name = "관리자 점검 모드", description = "실제 점검 모드 조회·변경 (API §9.4). 모두 ROLE_ADMIN 필요")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class AdminServiceModeController {

    static final String IF_MATCH_REQUIRED = "필수. 점검 모드를 조회한 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"3\"이면 \"3\"). 없으면 400, 버전이 다르면 409";
    private static final String ETAG_DESCRIPTION = "점검 모드 버전. 변경 시 If-Match에 그대로 보낸다";

    private final AdminServiceModeService service;

    public AdminServiceModeController(AdminServiceModeService service) {
        this.service = service;
    }

    static ServiceModeView view(ServiceModeRow row) {
        return new ServiceModeView(row.enabled(), row.message(), MaintenanceDisplay.time(row.expectedEndAt()),
                MaintenanceDisplay.time(row.updatedAt()));
    }

    private static ResponseEntity<ServiceModeView> withEtag(ServiceModeRow row) {
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(row.version())).body(view(row));
    }

    @Operation(summary = "점검 모드 조회", description = "DB에 저장된 값(enabled·문구·종료 예정·변경 시각)과 ETag. 상태 캐시를 거치지 않는다")
    @ApiResponse(responseCode = "200", description = "점검 모드",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"0\"")))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님")
    @GetMapping("/api/v1/admin/service-mode")
    public ResponseEntity<ServiceModeView> current() {
        return withEtag(service.current());
    }

    @Operation(summary = "점검 모드 변경 (전체 교체)",
            description = "enabled·문구·종료 예정을 모두 이 값으로 바꾼다. 값이 모두 같으면 변경 없음(버전·감사 그대로). "
                    + "종료 예정이 지나도 자동으로 해제되지 않는다. 같은 서버에는 커밋 직후, 다른 서버에는 최대 3초 뒤 반영된다")
    @ApiResponse(responseCode = "200", description = "변경됨(또는 변경 없음)",
            headers = @Header(name = "ETag", description = ETAG_DESCRIPTION, schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락, enabled 누락, 문구 공백·길이·문자, 시각 범위, 알 수 없는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: 관리자가 아님(잠금 뒤 재확인에서 권한이 회수된 경우 포함)")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치")
    @PutMapping("/api/v1/admin/service-mode")
    public ResponseEntity<ServiceModeView> update(@AuthenticationPrincipal Jwt jwt,
                                                  @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                  @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                  @RequestBody ServiceModeRequest request, HttpServletRequest http) {
        long version = EntityTags.required(ifMatch);
        String requestId = RequestIdFilter.serverGeneratedRequestId(http).orElse(null);
        return withEtag(service.update(CurrentUser.id(jwt), version, request, requestId));
    }
}
