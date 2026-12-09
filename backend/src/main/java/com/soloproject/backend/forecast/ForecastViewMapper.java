package com.soloproject.backend.forecast;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.forecast.dto.ForecastQualityView;
import com.soloproject.backend.forecast.dto.ForecastResponseView;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 내부 예측 결과 → 공개 응답 (API §5.0·§5.1, P6-0 결정 ①~④). 순수 변환이며 DB·HTTP·시스템 시계에 의존하지 않는다
 * ("오늘"은 호출자가 앱 Clock으로 구해 넘긴다). 값을 다시 계산하거나 반올림하지 않는다.
 */
public final class ForecastViewMapper {

    /**
     * balanceAsOf가 오늘보다 이 일수를 넘게 지났으면 staleBalance (SPEC §3.0). 프로필 응답({@code ProfileService.STALE_BALANCE_DAYS},
     * 패키지 전용 상수)과 같은 값·같은 비교(&gt; 35)다.
     */
    public static final long STALE_BALANCE_DAYS = 35;

    private ForecastViewMapper() {
    }

    /**
     * {@link ForecastOutcome}을 결과로 풀거나 공개 오류로 바꾼다 (SPEC §1.4 공개 오류 매핑). 런웨이 계열(P6-3·6-4)도 같은 매핑을 쓴다.
     * 업무 오류(422)는 Provider가 이미 {@link ApiException}으로 던진다.
     */
    public static ForecastView requireAvailable(ForecastOutcome outcome) {
        if (outcome instanceof ForecastOutcome.Available a) {
            return a.view();
        }
        ForecastOutcome.Unavailable u = (ForecastOutcome.Unavailable) outcome;
        throw new ApiException(errorCodeFor(u.reason()));
    }

    static ErrorCode errorCodeFor(ForecastOutcome.UnavailableReason reason) {
        return switch (reason) {
            case ANALYSIS_PENDING -> ErrorCode.ANALYSIS_IN_PROGRESS;
            case DATA_CHANGED -> ErrorCode.DATA_CHANGED;
        };
    }

    public static boolean staleBalance(LocalDate balanceAsOf, LocalDate today) {
        return ChronoUnit.DAYS.between(balanceAsOf, today) > STALE_BALANCE_DAYS;
    }

    /** 공통 품질 객체 (API §5.0) */
    public static ForecastQualityView quality(ForecastView v) {
        return new ForecastQualityView(v.source().name(), name(v.fallbackReason()), v.degraded(), v.lowConfidence(),
                v.dailyAverageScope().name(), month(v.requestedTargetMonth()), month(v.resultTargetMonth()),
                month(v.snapshotMonth()), v.dataAsOfDate(), time(v.generatedAt()), time(v.computedAt()),
                v.analysisIntegrity().name(), v.forecastRefreshFailed());
    }

    /** 예측 응답 (API §5.1). {@code today}는 KST 기준 오늘 (staleBalance) */
    public static ForecastResponseView response(ForecastView v, LocalDate today) {
        boolean variableOnly = v.dailyAverageScope() == ForecastView.DailyAverageScope.VARIABLE_ONLY;
        String average = decimal(v.dailyAverage());
        List<ForecastResponseView.FixedScheduleItem> schedule = v.fixedSchedule().stream()
                .map(i -> new ForecastResponseView.FixedScheduleItem(i.name(), i.amount(), i.billingDay()))
                .toList();
        Long predictedForRequested = v.predictedForRequestedMonth().isPresent()
                ? v.predictedForRequestedMonth().getAsLong() : null;
        ForecastQualityView q = quality(v);
        return new ForecastResponseView(v.requestedAsOfDate(), q.targetMonth(), q.resultTargetMonth(), q.snapshotMonth(),
                v.dataAsOfDate(), v.basisStart(), v.basisEnd(), v.observedDays(), decimal(v.coverageRatio()),
                predictedForRequested, v.predictedMonthlyExpense(), v.longTermMonthlyExpense(),
                v.fixedBreakdownAvailable(), v.fixedMonthlyTotal(), schedule, q.dailyAverageScope(),
                variableOnly ? average : null, variableOnly ? null : average, v.anomalyTotal(), q.lowConfidence(),
                q.source(), q.fallbackReason(), q.degraded(), q.analysisIntegrity(), q.forecastRefreshFailed(),
                q.generatedAt(), q.computedAt(), staleBalance(v.requestedAsOfDate(), today));
    }

    /** 소수 2자리 문자열 (API §1.2). 다시 반올림하지 않는다: 2자리를 넘는 값이 오면 계약 위반으로 예외(500) */
    static String decimal(BigDecimal value) {
        return value.setScale(2).toPlainString();
    }

    /** 일시 표시 (API §1.2): KST 오프셋, 초 단위 (프로필 응답 updatedAt과 같은 방식) */
    static OffsetDateTime time(Instant instant) {
        return instant == null ? null
                : instant.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }

    private static String month(YearMonth m) {
        return m == null ? null : m.toString();
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }
}
