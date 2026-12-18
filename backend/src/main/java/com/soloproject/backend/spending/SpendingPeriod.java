package com.soloproject.backend.spending;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

/**
 * 소비 조회 기간 (SPEC §3.G, API §5.6, P7-B A4). 기준 "오늘"은 서버 앱 {@code Clock}의 KST 날짜이며 클라이언트 날짜를 받지 않는다.
 * 모든 기간은 달력 월 기준이고 양 끝을 포함한다. 분석 기준일({@code as_of_date} = 프로필 {@code balance_as_of})과 다른 기준이다:
 * 소비 집계는 분석 결과가 아니라 원장 그대로의 집계다.
 * <ul>
 *   <li>{@link #THIS_MONTH}: [이번 달 1일, 오늘]</li>
 *   <li>{@link #LAST_MONTH}: [지난달 1일, 지난달 말일]</li>
 *   <li>{@link #LAST_3_MONTHS}: [2개월 전 달 1일, 오늘] (이번 달 포함 3개 달력 월)</li>
 *   <li>{@link #LAST_6_MONTHS}: [5개월 전 달 1일, 오늘] (이번 달 포함 6개 달력 월)</li>
 * </ul>
 */
public enum SpendingPeriod {
    THIS_MONTH, LAST_MONTH, LAST_3_MONTHS, LAST_6_MONTHS;

    /** 조회 기간 [from, to] (양 끝 포함) */
    public record Range(LocalDate from, LocalDate to) {

        public long days() {
            return ChronoUnit.DAYS.between(from, to) + 1;
        }
    }

    static final String FIELD = "period";
    static final String LABEL = "조회 기간";

    public Range resolve(LocalDate today) {
        YearMonth thisMonth = YearMonth.from(today);
        return switch (this) {
            case THIS_MONTH -> new Range(thisMonth.atDay(1), today);
            case LAST_MONTH -> {
                YearMonth last = thisMonth.minusMonths(1);
                yield new Range(last.atDay(1), last.atEndOfMonth());
            }
            case LAST_3_MONTHS -> new Range(thisMonth.minusMonths(2).atDay(1), today);
            case LAST_6_MONTHS -> new Range(thisMonth.minusMonths(5).atDay(1), today);
        };
    }

    /** 요청 값 해석. 없거나 지원하지 않는 값이면 {@code 400 INVALID_REQUEST}(field = period) */
    public static SpendingPeriod parse(String value) {
        List<String> names = Arrays.stream(values()).map(Enum::name).toList();
        if (value == null || value.isBlank()) {
            throw ApiException.invalid(FieldErrorDetail.of(FIELD, "must not be null", InputErrorKind.REQUIRED,
                    InputErrorMessages.required(LABEL)));
        }
        if (!names.contains(value)) {
            throw ApiException.invalid(FieldErrorDetail.of(FIELD, "must be one of " + String.join(", ", names),
                    InputErrorKind.UNSUPPORTED_VALUE, InputErrorMessages.allowedValues(LABEL, names)));
        }
        return valueOf(value);
    }
}
