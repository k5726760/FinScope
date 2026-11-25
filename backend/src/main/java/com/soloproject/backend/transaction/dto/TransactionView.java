package com.soloproject.backend.transaction.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

import io.swagger.v3.oas.annotations.media.Schema;
import com.soloproject.backend.transaction.LedgerTransaction;

/**
 * 외부 API 거래 표현 (API §4.4). DB의 amount_krw는 외부에서 amount (API §8.1).
 * 소수 값(anomalyScore, originalAmount)은 10진수 문자열 (API §1.2). boolean 필드는 record라 이름이 그대로 나간다.
 */
@Schema(description = "거래 (DB amount_krw → amount). 소수 값(anomalyScore·originalAmount)은 10진수 문자열")
public record TransactionView(
        long id, LocalDate transactedOn, String description, long amount, String txType, String entryKind,
        String category, String accountName, String source, String expenseType, String classificationReason,
        boolean isUserOverridden, boolean isExcluded, String exclusionReason, boolean isAnomaly, String anomalyScore,
        String originalAmount, String originalCurrency, boolean editable, long version) {

    public static TransactionView from(LedgerTransaction t) {
        return new TransactionView(t.getId(), t.getTransactedOn(), t.getDescription(), t.getAmountKrw(), t.getTxType(),
                t.getEntryKind(), t.getCategory(), t.getAccountName(), t.getSource(), t.getExpenseType(),
                t.getClassificationReason(), t.isUserOverridden(), t.isExcluded(), t.getExclusionReason(), t.isAnomaly(),
                plain(t.getAnomalyScore()), plain(t.getOriginalAmount()), t.getOriginalCurrency(), t.isManual(),
                t.getVersion());
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.toPlainString();
    }
}
