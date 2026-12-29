package com.soloproject.backend.transaction;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.idempotency.IdempotencyStore;
import com.soloproject.backend.ledger.domain.StandardCategories;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;
import com.soloproject.backend.transaction.dto.TransactionView;

import com.soloproject.backend.global.openapi.ApiDocSchemas;
import com.soloproject.backend.global.openapi.OpenApiConfig;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import tools.jackson.databind.JsonNode;

/** 수동 거래·거래 목록·분류 확정·표준 카테고리 (API §4.4~4.5). 사용자 ID는 JWT sub에서만 얻는다. */
@Tag(name = "수동 거래", description = "수동 등록·조회·수정·소프트 삭제·분류 확정 (API §4.4). 사용자 ID는 JWT에서만 얻는다")
@RestController
public class TransactionController {

    private static final Set<String> TX_TYPES = Set.of("INCOME", "EXPENSE");
    private static final Set<String> EXPENSE_TYPES = Set.of("FIXED", "VARIABLE", "UNCLASSIFIED");

    /*
     * If-Match 헤더 안내 (2026-12-03 P6-7d 개선 후보 6 승인). 고정 example을 두지 않는다: Swagger UI가 Try it out 입력 칸에 example을
     * 미리 채워 실제 버전과 다른 값이 그대로 전송되는 혼란이 있었다. 동작(필수 여부·400·409)은 바뀌지 않는다.
     */
    static final String IF_MATCH_REQUIRED = "필수. 이 거래를 조회한 응답의 ETag 값을 큰따옴표까지 그대로 넣으세요"
            + "(예: 응답 ETag가 \"3\"이면 \"3\"). 없으면 400, 버전이 다르면 409";
    static final String IF_MATCH_OPTIONAL_DELETE = "선택. 비워 두면 버전을 확인하지 않고 삭제합니다. 보낼 때는 이 거래를 조회한 응답의 ETag 값을 "
            + "큰따옴표까지 그대로 넣으세요(예: \"3\"). 버전이 다르면 409";

    private final TransactionService service;
    private final TransactionQueryService queries;
    /** 쓰기 API는 트랜잭션 바깥에서 교착 상태(40P01)만 1회 재시도한다 (AGENTS §2) */
    private final DeadlockRetry deadlockRetry;

    public TransactionController(TransactionService service, TransactionQueryService queries,
                                 DeadlockRetry deadlockRetry) {
        this.service = service;
        this.queries = queries;
        this.deadlockRetry = deadlockRetry;
    }

    @Operation(summary = "수동 거래 등록",
            description = "현금 거래 입력용, 원화만. 원장 버전 +1과 ClassificationRequested 이벤트를 같은 트랜잭션에 기록", security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "201", description = "등록됨 (같은 키·같은 요청 재전송도 저장된 201을 그대로 반환)",
            headers = @Header(name = "Location", description = "/api/v1/me/transactions/{id}"),
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApiDocSchemas.CreateTransactionResponse.class)))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 입력 검증 실패, Idempotency-Key 누락·100자 초과")
    @ApiResponse(responseCode = "409", description = "IDEMPOTENCY_KEY_REUSED: 같은 키로 다른 내용")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PostMapping("/api/v1/me/transactions")
    public ResponseEntity<String> create(@AuthenticationPrincipal Jwt jwt,
                                         @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true, description = "요청마다 새 UUID. 같은 키 재전송은 저장된 응답, 같은 키·다른 내용은 409. 최대 100자, 24시간 유효", example = "7c9e6679-7425-40de-944b-e07fc1f90ae7")
                                         @RequestHeader(value = IdempotencyStore.HEADER, required = false) String key,
                                         @Valid @RequestBody CreateTransactionRequest request) {
        long userId = CurrentUser.id(jwt);
        String idemKey = IdempotencyStore.requireKey(key);
        TransactionService.Stored r = deadlockRetry.run("transaction.create",
                () -> service.create(userId, idemKey, request));
        return ResponseEntity.status(r.status())
                .location(URI.create("/api/v1/me/transactions/" + r.transactionId()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(r.body());
    }

    @Operation(summary = "거래 목록 (커서 페이지네이션)",
            description = "정렬: transactedOn 내림차순, 같은 날은 id 내림차순. 다음 페이지는 nextCursor를 cursor로, 필터는 같은 값으로 다시 보낸다. 삭제된 거래는 나오지 않는다",
            security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: limit 범위 밖, 잘못된 cursor·날짜·txType·expenseType")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/transactions")
    public TransactionQueryService.Page list(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "페이지 크기 1~100", example = "50") @RequestParam(defaultValue = "50") @Min(value = 1, message = "must be between 1 and 100")
            @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor,
            @Parameter(description = "거래일 시작(포함) YYYY-MM-DD") @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "거래일 끝(포함) YYYY-MM-DD") @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @Parameter(schema = @Schema(allowableValues = {"INCOME", "EXPENSE"})) @RequestParam(required = false) String txType,
            @Parameter(schema = @Schema(allowableValues = {"FIXED", "VARIABLE", "UNCLASSIFIED"})) @RequestParam(required = false) String expenseType,
            @Parameter(description = "표준 카테고리 코드 (예: Groceries). 비워 두면 모든 카테고리") @RequestParam(required = false) String category,
            @RequestParam(required = false) Boolean isAnomaly,
            @Parameter(description = "true면 카드대금 등 집계 제외 거래도 포함") @RequestParam(defaultValue = "false") boolean includeExcluded,
            @Parameter(description = "가맹점 검색 (정규화 값 앞부분 일치)") @RequestParam(required = false) String q) {
        if (txType != null && !TX_TYPES.contains(txType)) {
            throw ApiException.invalid(FieldErrorDetail.of("txType", "must be INCOME or EXPENSE", InputErrorKind.UNSUPPORTED_VALUE,
                    InputErrorMessages.allowedValues(InputErrorMessages.label("txType"), List.of("INCOME", "EXPENSE"))));
        }
        if (expenseType != null && !EXPENSE_TYPES.contains(expenseType)) {
            throw ApiException.invalid(FieldErrorDetail.of("expenseType", "must be FIXED, VARIABLE or UNCLASSIFIED",
                    InputErrorKind.UNSUPPORTED_VALUE, InputErrorMessages.allowedValues(InputErrorMessages.label("expenseType"),
                            List.of("FIXED", "VARIABLE", "UNCLASSIFIED"))));
        }
        return queries.list(CurrentUser.id(jwt),
                new TransactionQueryService.Filter(from, to, txType, expenseType, category, isAnomaly, includeExcluded, q),
                limit, cursor);
    }

    @Operation(summary = "거래 한 건 조회", security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "200", description = "거래", headers = @Header(name = "ETag", description = "리소스 버전. 수정 시 If-Match에 그대로 보낸다", schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 숫자가 아닌 거래 번호")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨·다른 사용자의 거래 (구분하지 않음)")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<TransactionView> get(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId) {
        TransactionView view = service.get(CurrentUser.id(jwt), transactionId);
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(view.version())).body(view);
    }

    @Operation(summary = "수동 거래 수정",
            description = "수동 등록 거래만. 바꿀 필드만 보낸다. 값이 실제로 바뀌면 version·원장 버전 +1과 분석 결과 초기화, 같은 값이면 그대로",
            security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = ApiDocSchemas.PatchTransactionRequest.class))))
    @ApiResponse(responseCode = "200", description = "수정됨(또는 변경 없음)", headers = @Header(name = "ETag", description = "리소스 버전. 수정 시 If-Match에 그대로 보낸다", schema = @Schema(type = "string", example = "\"1\"")))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락, 잘못된 필드 값, 알 수 없는 필드")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·삭제됨·다른 사용자의 거래")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치 / TRANSACTION_NOT_EDITABLE: CSV 거래")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PatchMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<TransactionView> update(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
                                                  @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
                                                  @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                  @RequestBody JsonNode body) {
        long version = EntityTags.required(ifMatch);
        PatchFields patch = PatchFields.parse(body);
        long userId = CurrentUser.id(jwt);
        TransactionView view = deadlockRetry.run("transaction.update",
                () -> service.update(userId, transactionId, version, patch)).transaction();
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(view.version())).body(view);
    }

    @Operation(summary = "수동 거래 삭제 (소프트 삭제)",
            description = "수동 등록 거래만. 이미 삭제된 거래도 204(멱등). 삭제 후 목록·집계·관측 일수에서 빠진다", security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "204", description = "삭제됨 또는 이미 삭제됨")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 숫자가 아닌 거래 번호, 잘못된 If-Match 형식")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND: 없음·다른 사용자의 거래")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 보낸 If-Match와 버전 불일치 / TRANSACTION_NOT_EDITABLE: CSV 거래")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @DeleteMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
                                       @Parameter(in = ParameterIn.HEADER, name = "If-Match", description = IF_MATCH_OPTIONAL_DELETE)
                                       @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch) {
        Long version = ifMatch == null || ifMatch.isBlank() ? null : EntityTags.parse(ifMatch);
        long userId = CurrentUser.id(jwt);
        deadlockRetry.runVoid("transaction.delete", () -> service.delete(userId, transactionId, version));
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "분류 확정",
            description = "원장 값은 그대로 두고 분석 라벨만 확정 (CSV 포함 모든 지출). applyToSimilar면 같은 정규화 가맹점의 내 다른 지출도", security = @SecurityRequirement(name = OpenApiConfig.BEARER))
    @ApiResponse(responseCode = "200", description = "확정됨", headers = @Header(name = "ETag", description = "리소스 버전. 수정 시 If-Match에 그대로 보낸다", schema = @Schema(type = "string", example = "\"1\"")),
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApiDocSchemas.ExpenseTypeResponse.class)))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: If-Match 누락, 수입·카드대금·취소 행")
    @ApiResponse(responseCode = "404", description = "RESOURCE_NOT_FOUND")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 버전 불일치")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PatchMapping("/api/v1/me/transactions/{transactionId}/expense-type")
    public ResponseEntity<Map<String, Object>> confirmExpenseType(
            @AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true, description = IF_MATCH_REQUIRED)
            @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody ExpenseTypeRequest request) {
        long version = EntityTags.required(ifMatch);
        long userId = CurrentUser.id(jwt);
        boolean similar = Boolean.TRUE.equals(request.applyToSimilar());
        TransactionService.ExpenseTypeResult r = deadlockRetry.run("transaction.expenseType",
                () -> service.confirmExpenseType(userId, transactionId, version, request.expenseType(), similar));
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(r.transaction().version()))
                .body(Map.of("updatedCount", r.updatedCount(), "transaction", r.transaction()));
    }

    /** 표준 카테고리 (인증 불필요, API §4.5) */
    @Tag(name = "카테고리")
    @Operation(summary = "표준 카테고리 목록 (인증 불필요)")
    @ApiResponse(responseCode = "200", description = "22개",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApiDocSchemas.CategoriesResponse.class)))
    @GetMapping("/api/v1/categories")
    public Map<String, Object> categories() {
        return Map.of("items", StandardCategories.all());
    }
}
