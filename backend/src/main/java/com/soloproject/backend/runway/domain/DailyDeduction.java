package com.soloproject.backend.runway.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * 런웨이 시뮬레이션의 매일 차감 규칙 (SPEC §3.D, §1.4, P6-0 결정 ②). 예측의 {@code dailyAverageScope}와 1:1이다.
 * <ul>
 *   <li>{@link VariableOnly}: 변동비 일평균을 매일 차감하고 고정비는 일정(결제일)대로 따로 차감한다.</li>
 *   <li>{@link TotalExpense}: 고정비를 포함한 전체 지출 일평균만 매일 차감한다(단순 평균). 고정비 일정을 담을 자리가
 *       없으므로 고정비를 다시 차감할 수 없고, "구분 불가"를 "고정비 0원"으로 표현할 수도 없다.</li>
 * </ul>
 * 일평균은 0 이상, 소수 2자리 이하(Analytics·Core 일평균 출력 규칙), 안전 정수 범위 안이어야 한다.
 */
public sealed interface DailyDeduction permits DailyDeduction.VariableOnly, DailyDeduction.TotalExpense {

    /** 매일 차감하는 일평균 */
    BigDecimal dailyAverage();

    /** 변동비 일평균 + 고정비 일정. 빈 일정은 "고정비 없음"이다 */
    record VariableOnly(BigDecimal dailyAverage, List<FixedCharge> fixedSchedule) implements DailyDeduction {
        public VariableOnly {
            validateAverage(dailyAverage);
            fixedSchedule = List.copyOf(Objects.requireNonNull(fixedSchedule, "fixedSchedule"));
        }
    }

    /** 고정비를 포함한 전체 지출 일평균 (고정비 구분 불가) */
    record TotalExpense(BigDecimal dailyAverage) implements DailyDeduction {
        public TotalExpense {
            validateAverage(dailyAverage);
        }
    }

    /** 고정비 항목. {@code billingDay}가 그 달의 말일보다 크면 말일에 차감한다 */
    record FixedCharge(String name, long amount, int billingDay) {
        public FixedCharge {
            if (amount < 0 || amount > SafeAmount.MAX_SAFE_INTEGER) {
                throw new IllegalArgumentException("fixed charge amount must be within 0..2^53-1");
            }
            if (billingDay < 1 || billingDay > 31) {
                throw new IllegalArgumentException("billingDay must be between 1 and 31");
            }
        }
    }

    private static void validateAverage(BigDecimal average) {
        Objects.requireNonNull(average, "dailyAverage");
        if (average.signum() < 0) {
            throw new IllegalArgumentException("daily average must not be negative");
        }
        if (average.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("daily average must have at most 2 decimal places");
        }
        if (average.compareTo(BigDecimal.valueOf(SafeAmount.MAX_SAFE_INTEGER)) > 0) {
            throw new IllegalArgumentException("daily average must be within the safe integer range");
        }
    }
}
