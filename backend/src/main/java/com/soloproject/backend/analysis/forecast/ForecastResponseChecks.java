package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.util.Optional;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;

/**
 * 파서를 통과한 예측 응답의 저장·표시 범위 검사 (P5 5-6 F12·정밀도·안전 정수, 5-7 D11에서 추출). 값을 잘라내지 않는다.
 * Outbox 타입에 의존하지 않고 위반 종류만 돌려준다. 호출자가 자기 오류 모델로 바꾼다:
 * FORECAST 처리기({@link ForecastStageHandler#validate})는 기존 {@code StageFailure} 코드·상세 그대로,
 * {@link ForecastProvider}는 금액 범위 초과 = 422 {@code AMOUNT_OUT_OF_RANGE}, 나머지 = 내부 오류(500).
 * 검사 순서는 5-6과 같고 첫 위반 하나만 돌려준다.
 */
public final class ForecastResponseChecks {

    /** {@code monthly_pattern_snapshots.analytics_version VARCHAR(20)}: PostgreSQL은 문자(code point) 수로 센다 */
    public static final int ANALYTICS_VERSION_MAX = 20;
    /** {@code variable_daily_average NUMERIC(17,2)}의 정수부 자릿수 */
    public static final int DAILY_AVERAGE_INTEGER_DIGITS = 15;

    public enum Violation {
        /** 원 단위 금액이 0 ~ 2^53 − 1 밖 (5-6: FORECAST_OUT_OF_RANGE:AMOUNT) */
        AMOUNT_OUT_OF_SAFE_RANGE,
        /** analytics_version 20자 초과 (5-6: CONTRACT_VIOLATION:ANALYTICS_VERSION_TOO_LONG) */
        ANALYTICS_VERSION_TOO_LONG,
        /** 일평균 음수·소수 2자리 초과·정수부 15자리 초과 (5-6: FORECAST_OUT_OF_RANGE:DAILY_AVERAGE) */
        DAILY_AVERAGE_OUT_OF_RANGE,
        /** 수집 비율 0.00~1.00·소수 2자리 밖 (5-6: CONTRACT_VIOLATION:COVERAGE_RATIO_RANGE) */
        COVERAGE_RATIO_OUT_OF_RANGE
    }

    private ForecastResponseChecks() {
    }

    public static Optional<Violation> check(ForecastResponse r) {
        if (!r.withinSafeIntegerRange()) {
            return Optional.of(Violation.AMOUNT_OUT_OF_SAFE_RANGE);
        }
        if (r.analyticsVersion().codePointCount(0, r.analyticsVersion().length()) > ANALYTICS_VERSION_MAX) {
            return Optional.of(Violation.ANALYTICS_VERSION_TOO_LONG);
        }
        BigDecimal avg = r.variableDailyAverage();
        if (avg.signum() < 0 || avg.scale() > 2 || avg.precision() - avg.scale() > DAILY_AVERAGE_INTEGER_DIGITS) {
            return Optional.of(Violation.DAILY_AVERAGE_OUT_OF_RANGE);
        }
        BigDecimal cov = r.coverageRatio();
        if (cov.signum() < 0 || cov.compareTo(BigDecimal.ONE) > 0 || cov.scale() > 2) {
            return Optional.of(Violation.COVERAGE_RATIO_OUT_OF_RANGE);
        }
        return Optional.empty();
    }
}
