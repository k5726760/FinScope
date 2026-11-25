package com.soloproject.backend.global.openapi;

import java.time.LocalDate;
import java.util.List;

import com.soloproject.backend.ledger.domain.StandardCategories;
import com.soloproject.backend.transaction.dto.TransactionView;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 문서 전용 스키마. 실제 코드가 Map·원시 JSON 문자열로 응답하는 곳의 모양을 OpenAPI에 보여 주기 위한 것으로,
 * 런타임 응답에는 쓰지 않는다(API 계약·동작 변경 없음). 모양은 API.md §4.4~4.5와 같다.
 */
public final class ApiDocSchemas {

    private ApiDocSchemas() {
    }

    @Schema(name = "CreateTransactionResponse", description = "수동 등록 응답 (같은 키 재전송 시 저장된 같은 응답)")
    public record CreateTransactionResponse(
            TransactionView transaction,
            @Schema(description = "같은 날짜·금액·정규화 가맹점의 기존 거래 ID (저장은 하고 경고만)", example = "[]")
            List<Long> possibleDuplicates) {
    }

    @Schema(name = "ExpenseTypeResponse", description = "분류 확정 응답")
    public record ExpenseTypeResponse(
            @Schema(description = "실제로 바뀐 거래 수 (같은 값 재확정이면 0)", example = "1") int updatedCount,
            TransactionView transaction) {
    }

    @Schema(name = "CategoriesResponse", description = "표준 카테고리 목록 (22개)")
    public record CategoriesResponse(List<StandardCategories.Category> items) {
    }

    @Schema(name = "PatchTransactionRequest",
            description = "바꿀 필드만 보낸다. 보내지 않은 필드는 그대로. accountName만 null로 지울 수 있다. 다른 필드(source 등)는 400.")
    public record PatchTransactionRequest(
            @Schema(example = "2019-09-20", nullable = false) LocalDate transactedOn,
            @Schema(example = "전통시장 현금 (오타 수정)", maxLength = 200) String description,
            @Schema(example = "2300", minimum = "1", maximum = "999999999999") Long amount,
            @Schema(allowableValues = {"INCOME", "EXPENSE"}) String txType,
            @Schema(example = "Groceries", description = "GET /api/v1/categories 목록 안의 값") String category,
            @Schema(example = "Cash", maxLength = 50, nullable = true) String accountName) {
    }

    @Schema(name = "ImportAcceptedResponse", description = "업로드 접수 결과 (API §4.1)")
    public record ImportAcceptedResponse(
            @Schema(example = "12") long importId,
            @Schema(allowableValues = {"PENDING", "COMPLETED"}, example = "PENDING") String status,
            @Schema(description = "이미 COMPLETED된 같은 파일이면 기존 importId, 아니면 null", nullable = true) Long duplicateOf) {
    }
}
