package com.soloproject.backend.ingestion;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 국내 카드 이용내역 CSV — <b>가상의 테스트용 표준 형식 {@code SOLO-CARD-V1}</b> (SPEC §2.1, 2026-11-25 승인 D2).
 * 실제 카드사의 공식 규격이 아니다. 실제 형식은 구현체를 추가해 지원한다.
 * <ul>
 *   <li>헤더: {@code 이용일자,카드명,가맹점명,이용금액,업종,취소여부}. 인코딩 UTF-8 / UTF-8 BOM / CP949.</li>
 *   <li>금액은 원화 정수(천 단위 쉼표, 앞의 {@code -} 허용, 0 불가). 모든 행은 EXPENSE.</li>
 *   <li>취소여부·부호: N+양수 → 일반, Y+음수/양수 → 취소 행(절댓값), N+음수 → CANCEL_FLAG_CONFLICT, 그 밖 → INVALID_CANCEL_FLAG.</li>
 * </ul>
 */
@Component
public class DomesticCardCsvAdapter implements TransactionIngestionAdapter {

    public static final String SOURCE_TYPE = "DOMESTIC_CARD";
    public static final String FORMAT_NAME = "SOLO-CARD-V1";
    public static final List<String> HEADER = List.of("이용일자", "카드명", "가맹점명", "이용금액", "업종", "취소여부");

    private static final List<DateTimeFormatter> DATES = List.of(
            DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu.MM.dd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
    /** 원화 정수: 쉼표 없는 숫자 또는 올바른 천 단위 쉼표, 앞에 - 허용 */
    private static final Pattern AMOUNT = Pattern.compile("-?(\\d{1,3}(,\\d{3})+|\\d+)");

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
        String date = v.get(0), card = v.get(1), merchant = v.get(2), amount = v.get(3), industry = v.get(4),
                cancel = v.get(5);
        if (date.isEmpty() || card.isEmpty() || merchant.isEmpty() || amount.isEmpty() || industry.isEmpty()
                || cancel.isEmpty()) {
            throw new RowRejected(RowFailureReason.MISSING_FIELD);
        }
        LocalDate transactedOn = parseDate(date)
                .orElseThrow(() -> new RowRejected(RowFailureReason.INVALID_DATE));
        if (CsvText.length(merchant) > IngestionLimits.DESCRIPTION_MAX) {
            throw new RowRejected(RowFailureReason.DESCRIPTION_TOO_LONG);
        }
        if (!AMOUNT.matcher(amount).matches()) {
            throw new RowRejected(RowFailureReason.INVALID_AMOUNT);
        }
        BigDecimal signed = new BigDecimal(amount.replace(",", ""));
        if (signed.signum() == 0) {
            throw new RowRejected(RowFailureReason.INVALID_AMOUNT);
        }
        if (signed.abs().compareTo(BigDecimal.valueOf(MoneyRounding.MAX_INPUT_AMOUNT)) > 0) {
            throw new RowRejected(RowFailureReason.AMOUNT_OUT_OF_RANGE);
        }
        String category = DomesticCategoryMapping.toStandard(industry)
                .orElseThrow(() -> new RowRejected(RowFailureReason.UNKNOWN_CATEGORY));
        boolean refund = switch (cancel.toUpperCase(Locale.ROOT)) {
            case "Y" -> true;
            case "N" -> false;
            default -> throw new RowRejected(RowFailureReason.INVALID_CANCEL_FLAG);
        };
        if (!refund && signed.signum() < 0) {
            throw new RowRejected(RowFailureReason.CANCEL_FLAG_CONFLICT);
        }
        if (CsvText.length(card) > IngestionLimits.ACCOUNT_NAME_MAX) {
            throw new RowRejected(RowFailureReason.ACCOUNT_NAME_TOO_LONG);
        }
        return new RawTransaction(row.rowNumber(), transactedOn, merchant, signed.abs(), "KRW", "EXPENSE", refund,
                category, card);
    }

    private static Optional<LocalDate> parseDate(String value) {
        for (DateTimeFormatter f : DATES) {
            try {
                return Optional.of(LocalDate.parse(value, f));
            } catch (DateTimeParseException ignored) {
                // 다음 형식 시도
            }
        }
        return Optional.empty();
    }
}
