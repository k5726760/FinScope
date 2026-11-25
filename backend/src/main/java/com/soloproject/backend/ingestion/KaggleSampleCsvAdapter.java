package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.soloproject.backend.ledger.domain.StandardCategories;

/**
 * Kaggle D1 {@code personal_transactions.csv} 전용 (SPEC §2.1, DATASET §2.1).
 * 금액은 USD로 보고, 환율 적용은 공통 정규화가 한다. D1에는 환불·취소 행이 없으므로 취소 행을 만들지 않는다.
 */
@Component
public class KaggleSampleCsvAdapter implements TransactionIngestionAdapter {

    public static final String SOURCE_TYPE = "KAGGLE_SAMPLE";
    public static final List<String> HEADER =
            List.of("Date", "Description", "Amount", "Transaction Type", "Category", "Account Name");

    /** MM/DD/YYYY (앞자리 0 생략 허용) */
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("M/d/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    /** 양수, 소수 둘째 자리까지. 쉼표·지수 표기·부호 불가 */
    private static final Pattern AMOUNT = Pattern.compile("\\d+(\\.\\d{1,2})?");
    /** transactions.original_amount NUMERIC(15, 2)의 정수부 자릿수 */
    private static final int MAX_INTEGER_DIGITS = 13;

    @Override
    public String sourceType() {
        return SOURCE_TYPE;
    }

    @Override
    public ParseResult parse(byte[] content) {
        CsvText.Parsed parsed = CsvText.parse(content, HEADER);
        List<RawTransaction> rows = new ArrayList<>();
        List<RowFailure> failures = new ArrayList<>();
        for (CsvText.Row row : parsed.rows()) {
            try {
                rows.add(toRaw(row));
            } catch (RowRejected e) {
                failures.add(RowFailure.of(row.rowNumber(), e.reason));
            }
        }
        return new ParseResult(rows, failures, parsed.rows().size());
    }

    private static RawTransaction toRaw(CsvText.Row row) {
        List<String> v = row.values();
        if (v.size() != HEADER.size()) {
            throw new RowRejected(RowFailureReason.COLUMN_COUNT_MISMATCH);
        }
        String date = v.get(0), description = v.get(1), amount = v.get(2), type = v.get(3), category = v.get(4);
        String account = v.get(5).isEmpty() ? null : v.get(5);
        if (date.isEmpty() || description.isEmpty() || amount.isEmpty() || type.isEmpty() || category.isEmpty()) {
            throw new RowRejected(RowFailureReason.MISSING_FIELD);
        }
        LocalDate transactedOn;
        try {
            transactedOn = LocalDate.parse(date, DATE);
        } catch (DateTimeParseException e) {
            throw new RowRejected(RowFailureReason.INVALID_DATE);
        }
        if (CsvText.length(description) > IngestionLimits.DESCRIPTION_MAX) {
            throw new RowRejected(RowFailureReason.DESCRIPTION_TOO_LONG);
        }
        if (!AMOUNT.matcher(amount).matches()) {
            throw new RowRejected(RowFailureReason.INVALID_AMOUNT);
        }
        BigDecimal value = new BigDecimal(amount);
        if (value.signum() <= 0) {
            throw new RowRejected(RowFailureReason.INVALID_AMOUNT);
        }
        if (value.precision() - value.scale() > MAX_INTEGER_DIGITS) {
            throw new RowRejected(RowFailureReason.AMOUNT_OUT_OF_RANGE);
        }
        String txType = switch (type.toLowerCase(Locale.ROOT)) {
            case "debit" -> "EXPENSE";
            case "credit" -> "INCOME";
            default -> throw new RowRejected(RowFailureReason.UNKNOWN_TRANSACTION_TYPE);
        };
        if (!StandardCategories.contains(category)) {
            throw new RowRejected(RowFailureReason.UNKNOWN_CATEGORY);
        }
        if (account != null && CsvText.length(account) > IngestionLimits.ACCOUNT_NAME_MAX) {
            throw new RowRejected(RowFailureReason.ACCOUNT_NAME_TOO_LONG);
        }
        return new RawTransaction(row.rowNumber(), transactedOn, description, value, "USD", txType, false,
                category, account);
    }
}
