package com.soloproject.backend.account.profile;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import tools.jackson.databind.JsonNode;

/**
 * 내 정보 수정 (PY Y1, API §10.1). 사용자는 JWT에서만 얻는다(AGENTS §5). 이메일 인증 전에도 쓸 수 있고(SecurityConfig 이메일 인증 예외),
 * 점검 중에는 차단된다(점검 허용 목록 밖). 판정 순서 401 → 503 → If-Match(400) → 본문(400) → 잠금·버전(409·503).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class MeProfileController {

    static final String IF_MATCH_REQUIRED = "필수. 내 정보 조회(GET /api/v1/me) 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"0\"이면 \"0\"). 없으면 400, 버전이 다르면 409";

    private final NicknameService nicknameService;
    private final AccountLockTimeout accountLockTimeout;

    public MeProfileController(NicknameService nicknameService, AccountLockTimeout accountLockTimeout) {
        this.nicknameService = nicknameService;
        this.accountLockTimeout = accountLockTimeout;
    }

    @Operation(summary = "내 정보 수정 (닉네임)", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "nickname만 바꿀 수 있다(필수 필드). null 또는 빈 문자열이면 닉네임을 지운다. 2~12자, 한글·영문·숫자·_·-, 중간 공백 불가, "
                    + "예약어 불가, 중복 허용. 앞뒤 공백은 지우고 저장한다. 값이 같으면 변경 없음(버전 그대로). 이메일 인증 전에도 쓸 수 있고 "
                    + "기존 토큰은 계속 유효하다")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json",
            schema = @Schema(type = "object", requiredProperties = {"nickname"}),
            examples = {@ExampleObject(name = "등록·변경", value = "{\"nickname\":\"핀플래너\"}"),
                    @ExampleObject(name = "지우기", value = "{\"nickname\":null}")}))
    @ApiResponse(responseCode = "200", description = "수정됨(또는 변경 없음). 본문은 내 정보 조회와 같다",
            headers = @Header(name = "ETag", description = "새 프로필 버전", schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류, nickname 누락·규칙 위반, 지원하지 않는 필드")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: If-Match가 현재 프로필 버전과 다름. 아무것도 반영되지 않았다")
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중 / RESOURCE_BUSY: 같은 사용자의 "
            + "다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. 아무것도 반영되지 않았다",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PatchMapping("/api/v1/me")
    public ResponseEntity<MeResponse> update(@AuthenticationPrincipal Jwt jwt,
                                             @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                             @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                             @RequestBody JsonNode body) {
        long version = EntityTags.required(ifMatch);
        NicknamePatch patch = NicknamePatch.parse(body);
        long userId = CurrentUser.id(jwt);
        MeResponse me = accountLockTimeout.run("updateNickname", () -> nicknameService.update(userId, version, patch));
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(me.profileVersion())).body(me);
    }
}
