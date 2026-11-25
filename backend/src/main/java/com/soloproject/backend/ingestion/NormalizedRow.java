package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 적재할 한 행 (transactions 컬럼과 같은 값). 순수 값 객체.
 *
 * @param originalAmount   외화 원금액 (원화면 null)
 * @param originalCurrency 외화 통화 (원화면 null)
 * @param expenseType      UNCLASSIFIED / null(수입·카드대금·취소 행)
 * @param exclusionReason  CARD_PAYMENT / REFUND_UNMATCHED(취소 행의 매칭 전 상태) / null
 */
public record NormalizedRow(int rowNumber, LocalDate transactedOn, String description, String normalizedDescription,
                            long amountKrw, BigDecimal originalAmount, String originalCurrency, String txType,
                            String entryKind, String category, String accountName, String expenseType,
                            boolean excluded, String exclusionReason, String rowFingerprint) {

    public boolean isRefund() {
        return "REFUND".equals(entryKind);
    }
}
