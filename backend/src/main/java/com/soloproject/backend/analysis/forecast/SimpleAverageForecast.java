package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.YearMonth;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.money.MoneyRounding;

/**
 * 폴백 3단계 단순 평균 (SPEC §1.4, P5 5-7 D1·D2·D12). 순수 Java. 정식 Python 예측이 아니라 장애 대응용 제한적 추정이다.
 * <pre>
 * T = 기준 기간 적격 지출 중 이상 지출을 뺀 합 (FIXED·VARIABLE·UNCLASSIFIED 구분 없음)
 * A = 기준 기간 적격 이상 지출 합,  O = 관측 일수(중복 제거),  D = 대상 월 실제 일수,  C = 기준 기간 달력 일수
 * predicted = ⌈T × D ÷ O⌉,  longTerm = ⌈T × 30.4375 ÷ O⌉,  dailyAverage = T ÷ O (소수 2자리 HALF_UP),
 * coverageRatio = O ÷ C (소수 2자리 HALF_UP),  anomalyTotal = A
 * </pre>
 * 중간값을 반올림하지 않는다: 올림·HALF_UP은 정확한 몫에 한 번만 적용한다(표시용 일평균으로 다시 계산하지 않음).
 * 결과가 안전 정수 범위를 넘는지는 호출자가 {@link Result#withinSafeIntegerRange()}로 확인한다(넘어도 잘라내지 않는다).
 */
public final class SimpleAverageForecast {

    /** 평균 월 일수 (SPEC §3.D) */
    static final BigDecimal AVERAGE_DAYS_PER_MONTH = new BigDecimal("30.4375");
    static final int DISPLAY_SCALE = 2;
    /** 일평균 표시 범위: 스냅샷 컬럼 NUMERIC(17,2)와 같은 정수부 자릿수 */
    static final int DAILY_AVERAGE_INTEGER_DIGITS = ForecastResponseChecks.DAILY_AVERAGE_INTEGER_DIGITS;

    private SimpleAverageForecast() {
    }

    public record Result(BigInteger predictedMonthlyExpense, BigInteger longTermMonthlyExpense, BigDecimal dailyAverage,
                         BigDecimal coverageRatio, BigInteger anomalyTotal) {

        /** 공개 금액이 모두 0 ~ 2^53 − 1이고 일평균이 표시 범위 안인가 */
        public boolean withinSafeIntegerRange() {
            for (BigInteger v : new BigInteger[] {predictedMonthlyExpense, longTermMonthlyExpense, anomalyTotal}) {
                if (v.signum() < 0 || v.compareTo(ForecastResponse.MAX_SAFE_INTEGER) > 0) {
                    return false;
                }
            }
            return dailyAverage.precision() - dailyAverage.scale() <= DAILY_AVERAGE_INTEGER_DIGITS;
        }
    }

    /**
     * @param averagedTotal     T (0 이상)
     * @param anomalyTotal      A (0 이상)
     * @param observedDays      O (1 이상, C 이하. 30일 미만 판정은 호출자 책임)
     * @param basisCalendarDays C
     * @param targetMonth       대상 월 (D = 실제 일수)
     */
    public static Result compute(BigInteger averagedTotal, BigInteger anomalyTotal, int observedDays,
                                 int basisCalendarDays, YearMonth targetMonth) {
        if (averagedTotal.signum() < 0 || anomalyTotal.signum() < 0) {
            throw new IllegalArgumentException("totals must not be negative");
        }
        if (observedDays < 1 || observedDays > basisCalendarDays) {
            throw new IllegalArgumentException("observedDays must be between 1 and basisCalendarDays");
        }
        BigDecimal t = new BigDecimal(averagedTotal);
        BigDecimal o = BigDecimal.valueOf(observedDays);
        BigInteger predicted = t.multiply(BigDecimal.valueOf(targetMonth.lengthOfMonth()))
                .divide(o, 0, MoneyRounding.EXPECTED_EXPENSE).toBigIntegerExact();
        BigInteger longTerm = t.multiply(AVERAGE_DAYS_PER_MONTH)
                .divide(o, 0, MoneyRounding.EXPECTED_EXPENSE).toBigIntegerExact();
        BigDecimal daily = t.divide(o, DISPLAY_SCALE, MoneyRounding.DECIMAL_DISPLAY);
        BigDecimal coverage = o.divide(BigDecimal.valueOf(basisCalendarDays), DISPLAY_SCALE,
                MoneyRounding.DECIMAL_DISPLAY);
        return new Result(predicted, longTerm, daily, coverage, anomalyTotal);
    }
}
