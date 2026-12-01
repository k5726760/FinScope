package com.soloproject.backend.analytics.client.dto;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * 예측 응답 (API §7.3). 원 단위 금액은 {@link BigInteger}로 받는다: Python 정수는 크기 제한이 없어
 * Java {@code long}을 넘을 수 있고, 잘리거나 넘치지 않게 그대로 담은 뒤 저장·외부 응답 전에 범위를 검사한다.
 * 범위를 넘는 것은 계약 위반이 아니라 저장·표시 범위 문제라서 여기서 예외로 바꾸지 않는다({@link #withinSafeIntegerRange()}).
 * {@code source}·{@code basis_months}는 Core가 붙이는 값이라 없다 (P4 결정 C2).
 *
 * @param targetMonth         {@code YYYY-MM} (as_of_date가 속한 달)
 * @param variableDailyAverage 소수 둘째 자리 (≥ 0)
 * @param coverageRatio       소수 둘째 자리 (≥ 0)
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ForecastResponse(String analyticsVersion, long ledgerVersion, long analysisVersion, long profileVersion,
                               LocalDate asOfDate, String targetMonth, BigInteger predictedMonthlyExpense,
                               BigInteger longTermMonthlyExpense, BigInteger fixedMonthlyTotal,
                               BigDecimal variableDailyAverage, List<FixedScheduleItem> fixedSchedule,
                               BigInteger anomalyTotal, int observedDays, BigDecimal coverageRatio,
                               boolean lowConfidence) {

    /** JavaScript 안전 정수 2^53 − 1 (API §1.2, SPEC §2.3) */
    public static final BigInteger MAX_SAFE_INTEGER = BigInteger.TWO.pow(53).subtract(BigInteger.ONE);

    public ForecastResponse {
        fixedSchedule = List.copyOf(fixedSchedule);
    }

    /**
     * 모든 원 단위 금액이 0 이상 2^53 − 1 이하인가. false면 화면에 정확한 값을 줄 수 없다
     * (외부 API는 422 AMOUNT_OUT_OF_RANGE, 예측 단계는 P5 N2 정책). 일평균의 저장 범위는 저장 단계(5-6)에서 따로 본다.
     */
    @JsonIgnore
    public boolean withinSafeIntegerRange() {
        return Stream.concat(Stream.of(predictedMonthlyExpense, longTermMonthlyExpense, fixedMonthlyTotal, anomalyTotal),
                        fixedSchedule.stream().map(FixedScheduleItem::amount))
                .allMatch(v -> v.signum() >= 0 && v.compareTo(MAX_SAFE_INTEGER) <= 0);
    }

    /** @param amount 1 이상 (Python {@code AmountKrw}) */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record FixedScheduleItem(String name, BigInteger amount, int billingDay) {
    }
}
