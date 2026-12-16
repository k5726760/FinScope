package com.soloproject.backend.account.profile.image;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * 내 프로필 사진 (PY Y2, API §10.3). 경로에 사용자 id가 없고 인증 주체 자신의 사진만 다룬다(관리자도 다른 사용자 사진 경로 없음).
 * 접근: 셋 다 JWT 필요·점검 중 차단. 조회·삭제는 이메일 인증 예외, 등록은 이메일 인증 필요(SecurityConfig). 판정 순서 401 → 503 → 403 →
 * (등록만) 요청 제한 429·{@code Content-Length} 413({@link ProfileImageUploadPrecheckFilter}) → 멀티파트 해석 → If-Match 400 → 파일 400·413 →
 * 잠금·버전(409·503).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class ProfileImageController {

    static final String IF_MATCH_REQUIRED = "필수. 내 정보 조회(GET /api/v1/me) 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"0\"이면 \"0\"). 없으면 400, 버전이 다르면 409";
    static final String FILE_NAME = "profile.jpg";

    private final ProfileImageProcessor processor;
    private final ProfileImageService service;

    public ProfileImageController(ProfileImageProcessor processor, ProfileImageService service) {
        this.processor = processor;
        this.service = service;
    }

    @Operation(summary = "내 프로필 사진 조회", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "256×256 JPEG. 등록하지 않았으면 204(본문 없음)이며 화면은 기본 아이콘을 보인다. 이메일 인증 전에도 부를 수 있다")
    @ApiResponse(responseCode = "200", description = "사진", content = @Content(mediaType = "image/jpeg",
            schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "204", description = "등록된 사진 없음")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR: 등록된 사진 파일을 읽지 못함")
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중")
    @GetMapping(SecurityConfig.PROFILE_IMAGE_PATH)
    public ResponseEntity<byte[]> get(@AuthenticationPrincipal Jwt jwt) {
        Optional<byte[]> image = service.read(CurrentUser.id(jwt));
        if (image.isEmpty()) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(FILE_NAME).build().toString())
                .body(image.get());
    }

    @Operation(summary = "내 프로필 사진 등록·변경", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "multipart/form-data 파트 file. JPG·PNG(실제 파일 형식으로 판정), 2MB 이하, 가로·세로 64~4096px. 가운데를 정사각형으로 "
                    + "잘라 256×256 JPEG로 다시 만들어 저장한다(사진 정보·위치 등 메타데이터는 남지 않는다). 이메일 인증이 필요하고 사용자당 1시간 10회까지 "
                    + "시도할 수 있다(성공·실패 모두 셈)")
    @ApiResponse(responseCode = "200", description = "등록됨. 본문은 내 정보 조회와 같다",
            headers = @Header(name = "ETag", description = "새 프로필 버전", schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류, file 없음·형식·해상도·손상")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증 전")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: If-Match가 현재 프로필 버전과 다름. 아무것도 반영되지 않았다")
    @ApiResponse(responseCode = "413", description = "FILE_TOO_LARGE: 사진 2MB 초과")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 1시간 10회 초과",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중 / RESOURCE_BUSY: 같은 사용자의 "
            + "다른 작업이 끝나지 않아 처리하지 못함. 아무것도 반영되지 않았다",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PutMapping(path = SecurityConfig.PROFILE_IMAGE_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<MeResponse> put(@AuthenticationPrincipal Jwt jwt,
                                          @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                          @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                          @Parameter(description = "사진 파일 (JPG·PNG, 2MB 이하)")
                                          @RequestPart(value = ProfileImageErrors.FIELD, required = false) MultipartFile file) {
        long version = EntityTags.required(ifMatch);
        if (file == null || file.isEmpty()) {
            throw ProfileImageErrors.of(ProfileImageProcessor.Reason.EMPTY);
        }
        if (file.getSize() > ProfileImageProcessor.MAX_BYTES) {
            throw ProfileImageErrors.tooLarge();
        }
        byte[] jpeg;
        try {
            jpeg = processor.process(file.getBytes());
        } catch (ProfileImageProcessor.Rejected e) {
            throw ProfileImageErrors.of(e.reason());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read uploaded profile image", e);
        }
        MeResponse me = service.replace(CurrentUser.id(jwt), version, jpeg);
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(me.profileVersion())).body(me);
    }

    @Operation(summary = "내 프로필 사진 삭제", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "사진을 지우고 기본 아이콘으로 돌아간다. 등록된 사진이 없으면 변경 없음(버전 그대로). 이메일 인증 전에도 부를 수 있다")
    @ApiResponse(responseCode = "200", description = "삭제됨(또는 변경 없음). 본문은 내 정보 조회와 같다",
            headers = @Header(name = "ETag", description = "프로필 버전", schema = @Schema(type = "string", example = "\"2\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락·형식 오류")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: If-Match가 현재 프로필 버전과 다름")
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중 / RESOURCE_BUSY",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @DeleteMapping(SecurityConfig.PROFILE_IMAGE_PATH)
    public ResponseEntity<MeResponse> delete(@AuthenticationPrincipal Jwt jwt,
                                             @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                             @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch) {
        long version = EntityTags.required(ifMatch);
        MeResponse me = service.remove(CurrentUser.id(jwt), version);
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(me.profileVersion())).body(me);
    }
}
