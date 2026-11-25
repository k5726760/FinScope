package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.ledger.domain.DescriptionNormalizer;
import com.soloproject.backend.ledger.domain.RowFingerprintGenerator;
import com.soloproject.backend.ledger.domain.StandardCategories;

/**
 * 어댑터 공통 정규화 (SPEC §2.2~2.4). Spring·DB 의존성 없는 순수 로직이다.
 * <ul>
 *   <li>미래 날짜: 접수 시점 KST 날짜(referenceDate)보다 뒤면 FUTURE_DATE 행 실패. 수집 기간에도 넣지 않는다.</li>
 *   <li>환율: 외화(USD) 금액 × 요청 환율, {@link MoneyRounding#CURRENCY_CONVERSION}(HALF_UP)으로 원 단위. 기본 환율을 넣지 않는다.</li>
 *   <li>원화 금액은 1 ~ 999,999,999,999원. 벗어나면 AMOUNT_OUT_OF_RANGE.</li>
 *   <li>집계 제외: 취소 행 → REFUND_UNMATCHED(매칭은 적재 트랜잭션에서), Credit Card Payment → CARD_PAYMENT.</li>
 *   <li>fingerprint: amount_key는 외화면 원통화·원금액(환율 무관), occurrence_index는 파일 안에서 앞의 일곱 값이 같은 행의 순번.</li>
 * </ul>
 */
public final class IngestionNormalizer {

    private static final BigDecimal MAX = BigDecimal.valueOf(MoneyRounding.MAX_INPUT_AMOUNT);

    private IngestionNormalizer() {
    }

    /**
     * @param exchangeRate  외화 파일의 환율 (원화 파일이면 null). 외화 행이 있는데 null이면 IllegalArgumentException
     * @param referenceDate 업로드 접수 시점의 KST 날짜
     */
    public static NormalizedImport normalize(long userId, ParseResult parsed, BigDecimal exchangeRate,
                                             LocalDate referenceDate) {
        Objects.requireNonNull(referenceDate, "referenceDate");
        List<NormalizedRow> rows = new ArrayList<>();
        List<RowFailure> failures = new ArrayList<>(parsed.failures());
        Map<String, Integer> occurrences = new HashMap<>();
        LocalDate start = null;
        LocalDate end = null;

        for (RawTransaction raw : parsed.rows()) {
            if (raw.transactedOn().isAfter(referenceDate)) {
                failures.add(RowFailure.of(raw.rowNumber(), RowFailureReason.FUTURE_DATE));
                continue;
            }
            boolean foreign = !"KRW".equals(raw.currency());
            long amountKrw;
            if (foreign) {
                if (exchangeRate == null) {
                    throw new IllegalArgumentException("exchange rate required for " + raw.currency());
                }
                BigDecimal krw = raw.amount().multiply(exchangeRate).setScale(0, MoneyRounding.CURRENCY_CONVERSION);
                if (krw.signum() <= 0 || krw.compareTo(MAX) > 0) {
                    failures.add(RowFailure.of(raw.rowNumber(), RowFailureReason.AMOUNT_OUT_OF_RANGE));
                    continue;
                }
                amountKrw = krw.longValueExact();
            } else {
                if (raw.amount().stripTrailingZeros().scale() > 0 || raw.amount().signum() <= 0
                        || raw.amount().compareTo(MAX) > 0) {
                    failures.add(RowFailure.of(raw.rowNumber(), RowFailureReason.AMOUNT_OUT_OF_RANGE));
                    continue;
                }
                amountKrw = raw.amount().longValueExact();
            }
            String normalized = DescriptionNormalizer.normalize(raw.description());
            if (CsvText.length(normalized) > IngestionLimits.DESCRIPTION_MAX) {
                failures.add(RowFailure.of(raw.rowNumber(), RowFailureReason.DESCRIPTION_TOO_LONG));
                continue;
            }

            String entryKind = raw.refund() ? "REFUND" : "NORMAL";
            String expenseType;
            boolean excluded;
            String exclusionReason;
            if (raw.refund()) {
                expenseType = null;
                excluded = true;
                exclusionReason = "REFUND_UNMATCHED";
            } else if (StandardCategories.isCardPayment(raw.category())) {
                expenseType = null;
                excluded = true;
                exclusionReason = "CARD_PAYMENT";
            } else {
                expenseType = "EXPENSE".equals(raw.txType()) ? "UNCLASSIFIED" : null;
                excluded = false;
                exclusionReason = null;
            }

            BigDecimal originalAmount = foreign ? raw.amount().setScale(2) : null;
            String originalCurrency = foreign ? raw.currency() : null;
            String amountKey = foreign
                    ? RowFingerprintGenerator.foreignAmountKey(raw.currency(), raw.amount())
                    : RowFingerprintGenerator.krwAmountKey(amountKrw);
            String account = raw.accountName();
            String occurrenceKey = String.join("\u001F", raw.transactedOn().toString(), raw.txType(), entryKind,
                    normalized, amountKey, account == null ? "" : account);
            int occurrence = occurrences.merge(occurrenceKey, 1, Integer::sum) - 1;
            String fingerprint = RowFingerprintGenerator.csv(userId, raw.transactedOn(), raw.txType(), entryKind,
                    normalized, amountKey, account, occurrence);

            rows.add(new NormalizedRow(raw.rowNumber(), raw.transactedOn(), raw.description(), normalized, amountKrw,
                    originalAmount, originalCurrency, raw.txType(), entryKind, raw.category(), account, expenseType,
                    excluded, exclusionReason, fingerprint));
            start = start == null || raw.transactedOn().isBefore(start) ? raw.transactedOn() : start;
            end = end == null || raw.transactedOn().isAfter(end) ? raw.transactedOn() : end;
        }
        failures.sort(Comparator.comparingInt(RowFailure::row));
        return new NormalizedImport(rows, failures, parsed.totalRows(), start, end);
    }
}
