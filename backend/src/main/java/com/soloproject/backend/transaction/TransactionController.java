package com.soloproject.backend.transaction;

import java.net.URI;
import java.time.LocalDate;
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

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.idempotency.IdempotencyStore;
import com.soloproject.backend.ledger.domain.StandardCategories;
import com.soloproject.backend.transaction.dto.CreateTransactionRequest;
import com.soloproject.backend.transaction.dto.ExpenseTypeRequest;
import com.soloproject.backend.transaction.dto.TransactionView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import tools.jackson.databind.JsonNode;

/** 수동 거래·거래 목록·분류 확정·표준 카테고리 (API §4.4~4.5). 사용자 ID는 JWT sub에서만 얻는다. */
@RestController
public class TransactionController {

    private static final Set<String> TX_TYPES = Set.of("INCOME", "EXPENSE");
    private static final Set<String> EXPENSE_TYPES = Set.of("FIXED", "VARIABLE", "UNCLASSIFIED");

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

    @PostMapping("/api/v1/me/transactions")
    public ResponseEntity<String> create(@AuthenticationPrincipal Jwt jwt,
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

    @GetMapping("/api/v1/me/transactions")
    public TransactionQueryService.Page list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "50") @Min(value = 1, message = "must be between 1 and 100")
            @Max(value = 100, message = "must be between 1 and 100") int limit,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String txType,
            @RequestParam(required = false) String expenseType,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Boolean isAnomaly,
            @RequestParam(defaultValue = "false") boolean includeExcluded,
            @RequestParam(required = false) String q) {
        if (txType != null && !TX_TYPES.contains(txType)) {
            throw ApiException.invalid("txType", "must be INCOME or EXPENSE");
        }
        if (expenseType != null && !EXPENSE_TYPES.contains(expenseType)) {
            throw ApiException.invalid("expenseType", "must be FIXED, VARIABLE or UNCLASSIFIED");
        }
        return queries.list(CurrentUser.id(jwt),
                new TransactionQueryService.Filter(from, to, txType, expenseType, category, isAnomaly, includeExcluded, q),
                limit, cursor);
    }

    @GetMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<TransactionView> get(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId) {
        TransactionView view = service.get(CurrentUser.id(jwt), transactionId);
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(view.version())).body(view);
    }

    @PatchMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<TransactionView> update(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
                                                  @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                                  @RequestBody JsonNode body) {
        long version = EntityTags.required(ifMatch);
        PatchFields patch = PatchFields.parse(body);
        long userId = CurrentUser.id(jwt);
        TransactionView view = deadlockRetry.run("transaction.update",
                () -> service.update(userId, transactionId, version, patch)).transaction();
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(view.version())).body(view);
    }

    @DeleteMapping("/api/v1/me/transactions/{transactionId}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
                                       @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch) {
        Long version = ifMatch == null || ifMatch.isBlank() ? null : EntityTags.parse(ifMatch);
        long userId = CurrentUser.id(jwt);
        deadlockRetry.runVoid("transaction.delete", () -> service.delete(userId, transactionId, version));
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/api/v1/me/transactions/{transactionId}/expense-type")
    public ResponseEntity<Map<String, Object>> confirmExpenseType(
            @AuthenticationPrincipal Jwt jwt, @PathVariable long transactionId,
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
    @GetMapping("/api/v1/categories")
    public Map<String, Object> categories() {
        return Map.of("items", StandardCategories.all());
    }
}
