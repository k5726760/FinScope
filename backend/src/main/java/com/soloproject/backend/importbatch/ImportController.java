package com.soloproject.backend.importbatch;

import java.net.URI;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.soloproject.backend.global.openapi.ApiDocSchemas;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.idempotency.IdempotencyStore;
import com.soloproject.backend.importbatch.dto.ImportView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** CSV 업로드 접수·상태·이력 (API §4.1~4.3). 사용자 ID는 JWT sub에서만 얻는다 (AGENTS §5). */
@Tag(name = "CSV 업로드", description = "업로드 접수(비동기 적재)·처리 상태·이력 (API §4.1~4.3). 사용자 ID는 JWT에서만 얻는다")
@RestController
public class ImportController {

    private final ImportUploadService uploads;
    private final ImportQueryService queries;

    public ImportController(ImportUploadService uploads, ImportQueryService queries) {
        this.uploads = uploads;
        this.queries = queries;
    }

    @Operation(summary = "CSV 업로드 접수",
            description = "파일을 저장하고 PENDING으로 접수한다(202). 실제 적재는 워커가 비동기로 한다. 같은 사용자의 처리 중 업로드는 1건만. "
                    + "이미 COMPLETED된 같은 파일이면 새로 접수하지 않고 200 + duplicateOf",
            security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "202", description = "접수됨 (같은 키·같은 요청 재전송도 저장된 응답을 그대로 반환)",
            headers = @Header(name = "Location", description = "/api/v1/me/imports/{importId}"),
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApiDocSchemas.ImportAcceptedResponse.class)))
    @ApiResponse(responseCode = "200", description = "이미 COMPLETED된 같은 파일: duplicateOf = 기존 importId",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApiDocSchemas.ImportAcceptedResponse.class)))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST(Idempotency-Key·sourceType·exchangeRate), "
            + "INVALID_FILE_FORMAT(확장자·빈 파일·인코딩·헤더·CSV 구조)")
    @ApiResponse(responseCode = "409", description = "IMPORT_IN_PROGRESS, IDEMPOTENCY_KEY_REUSED")
    @ApiResponse(responseCode = "413", description = "FILE_TOO_LARGE: 10MB 초과")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PostMapping(path = "/api/v1/me/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> upload(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true,
                    description = "요청마다 새 UUID. 같은 키 재전송은 저장된 응답, 같은 키·다른 파일은 409. 최대 100자, 24시간 유효")
            @RequestHeader(value = IdempotencyStore.HEADER, required = false) String key,
            @Parameter(description = "CSV 파일 (10MB 이하, .csv)") @RequestPart(value = "file", required = false) MultipartFile file,
            @Parameter(description = "KAGGLE_SAMPLE | DOMESTIC_CARD(가상 테스트 형식 SOLO-CARD-V1)", required = true)
            @RequestParam(value = "sourceType", required = false) String sourceType,
            @Parameter(description = "KAGGLE_SAMPLE이면 필수인 10진수 문자열 환율 (예: 1345, 데모·테스트 값). DOMESTIC_CARD면 보내지 않는다")
            @RequestParam(value = "exchangeRate", required = false) String exchangeRate) {
        long userId = CurrentUser.id(jwt);
        String idemKey = IdempotencyStore.requireKey(key, ImportErrorMessages.KEY_MISSING, ImportErrorMessages.KEY_INVALID);
        ImportAcceptance.Result r = uploads.upload(userId, idemKey, file, sourceType, exchangeRate);
        return ResponseEntity.status(r.status())
                .location(URI.create("/api/v1/me/imports/" + r.importId()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(r.body());
    }

    @Operation(summary = "업로드 처리 상태",
            description = "PENDING/PROCESSING 동안 2초 간격 폴링 권장. failedRows·warnings는 최대 100건",
            security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "200", description = "처리 상태")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 숫자가 아닌 업로드 번호")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없거나 다른 사용자의 업로드")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/imports/{importId}")
    public ImportView get(@AuthenticationPrincipal Jwt jwt, @PathVariable long importId) {
        return queries.get(CurrentUser.id(jwt), importId);
    }

    @Operation(summary = "업로드 이력 (커서 페이지네이션)", description = "정렬: createdAt, id 내림차순",
            security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖, 잘못된 cursor")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/imports")
    public ImportQueryService.Page list(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "페이지 크기 1~100", example = "20") @RequestParam(defaultValue = "20")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        return queries.list(CurrentUser.id(jwt), limit, cursor);
    }
}
