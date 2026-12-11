package com.soloproject.backend.profile;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.profile.dto.ProfileResponse;

import com.soloproject.backend.global.openapi.OpenApiConfig;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/** 재무 프로필 (API §3). 사용자 ID는 JWT sub에서만 얻는다. */
@Tag(name = "재무 프로필", description = "잔액·급여 설정 (API §3). 낙관적 락: ETag / If-Match")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class ProfileController {

    private final ProfileService service;
    private final DeadlockRetry deadlockRetry;

    public ProfileController(ProfileService service, DeadlockRetry deadlockRetry) {
        this.service = service;
        this.deadlockRetry = deadlockRetry;
    }

    @Operation(summary = "재무 프로필 조회", description = "monthlyIncome(환산 월급)·staleBalance는 계산값")
    @ApiResponse(responseCode = "200", description = "프로필", headers = @Header(name = "ETag",
            description = "프로필 버전. 수정 시 If-Match에 그대로 보낸다", schema = @Schema(type = "string", example = "\"0\"")))
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 프로필이 아직 없음")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/financial-profile")
    public ResponseEntity<ProfileResponse> get(@AuthenticationPrincipal Jwt jwt) {
        ProfileService.Result r = service.get(CurrentUser.id(jwt));
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(r.version())).body(r.body());
    }

    @Operation(summary = "재무 프로필 생성 또는 전체 교체",
            description = "없으면 If-Match 없이 생성(201). 있으면 If-Match 필수(200). 모든 값이 같으면 버전·ETag·이벤트가 바뀌지 않는다. 실제 변경 시 ForecastRequested 기록")
    @ApiResponse(responseCode = "201", description = "생성됨", headers = @Header(name = "ETag",
            description = "프로필 버전", schema = @Schema(type = "string", example = "\"0\"")))
    @ApiResponse(responseCode = "200", description = "수정됨(또는 변경 없음)", headers = @Header(name = "ETag",
            description = "프로필 버전", schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 검증 실패(주기별 필드 조합, 범위, 미래 기준일), 프로필이 있는데 If-Match 누락")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치, 동시 최초 생성")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PutMapping("/api/v1/me/financial-profile")
    public ResponseEntity<ProfileResponse> put(@AuthenticationPrincipal Jwt jwt,
                                               @Parameter(in = ParameterIn.HEADER, name = "If-Match",
                                                       description = "최초 생성: 비워 두세요(프로필이 없을 때 보내면 409). "
                                                               + "기존 프로필 수정: 필수. 직전 조회(GET) 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
                                                               + "(예: 응답 ETag가 \"3\"이면 \"3\"). 없으면 400, 버전이 다르면 409")
                                               @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                               @Valid @RequestBody ProfileRequest request) {
        Long version = ifMatch == null || ifMatch.isBlank() ? null : EntityTags.parse(ifMatch);
        long userId = CurrentUser.id(jwt);
        ProfileService.Result r = deadlockRetry.run("profile.put", () -> service.put(userId, request, version));
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.ETAG, EntityTags.format(r.version()))
                .body(r.body());
    }
}
