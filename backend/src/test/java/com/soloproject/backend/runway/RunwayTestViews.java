package com.soloproject.backend.runway;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import com.soloproject.backend.analysis.forecast.ForecastSource;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastView.AnalysisIntegrity;
import com.soloproject.backend.analysis.forecast.ForecastView.DailyAverageScope;
import com.soloproject.backend.analysis.forecast.ForecastView.DataVersions;
import com.soloproject.backend.analysis.forecast.ForecastView.FallbackReason;
import com.soloproject.backend.analysis.forecast.ForecastView.FixedItem;
import com.soloproject.backend.profile.domain.PayCycle;

/** P6-3 단위 테스트용 직접 만든 예측 결과·프로필 (DB·Spring 없음) */
final class RunwayTestViews {

    static final LocalDate AS_OF = LocalDate.of(2019, 10, 1);
    static final Instant COMPUTED = Instant.parse("2026-12-01T01:00:00Z");
    static final List<FixedItem> SCHEDULE = List.of(new FixedItem("Rent", 500_000, 5));

    private RunwayTestViews() {
    }

    static ForecastView analytics(DataVersions current) {
        return new ForecastView(ForecastSource.ANALYTICS, null, AS_OF, YearMonth.from(AS_OF), YearMonth.from(AS_OF), null,
                AS_OF, LocalDate.of(2019, 7, 1), LocalDate.of(2019, 9, 30), 3, 92, new BigDecimal("1.00"), 810_000, 804_375,
                true, 500_000L, SCHEDULE, new BigDecimal("10000.00"), DailyAverageScope.VARIABLE_ONLY, 0, false, false,
                current, current, true, true, true, false, AnalysisIntegrity.OK, false, "rules-v4.1", null, COMPUTED);
    }

    /** 스냅샷: 결과 버전(data)과 현재 버전(current)이 다를 수 있다 */
    static ForecastView snapshot(DataVersions data, DataVersions current, boolean previousMonth, String average) {
        YearMonth result = previousMonth ? YearMonth.of(2019, 9) : YearMonth.from(AS_OF);
        LocalDate dataAsOf = previousMonth ? LocalDate.of(2019, 9, 20) : AS_OF;
        return new ForecastView(ForecastSource.SNAPSHOT, FallbackReason.ANALYTICS_OUTAGE, AS_OF, YearMonth.from(AS_OF),
                result, previousMonth ? result : null, dataAsOf, LocalDate.of(2019, 6, 1), LocalDate.of(2019, 8, 31), 3, 92,
                new BigDecimal("1.00"), 790_000, 804_375, true, 500_000L, SCHEDULE, new BigDecimal(average),
                DailyAverageScope.VARIABLE_ONLY, 0, false, true, data, current, data.sameAs(current), !previousMonth,
                !previousMonth, false, AnalysisIntegrity.OK, false, "rules-v4.1", Instant.parse("2026-11-20T00:00:00Z"),
                COMPUTED);
    }

    static ForecastView simpleAverage(DataVersions current, String totalAverage, long longTerm) {
        return new ForecastView(ForecastSource.SIMPLE_AVERAGE, FallbackReason.ANALYTICS_OUTAGE, AS_OF,
                YearMonth.from(AS_OF), YearMonth.from(AS_OF), null, AS_OF, LocalDate.of(2019, 7, 1),
                LocalDate.of(2019, 9, 30), 3, 92, new BigDecimal("1.00"), 1, longTerm, false, null, List.of(),
                new BigDecimal(totalAverage), DailyAverageScope.TOTAL_EXPENSE, 0, true, true, current, current, true, true,
                true, false, AnalysisIntegrity.OK, false, null, null, COMPUTED);
    }

    static RunwayProfile monthly(long version, long balance) {
        return new RunwayProfile(version, balance, AS_OF, PayCycle.MONTHLY, 3_000_000, 25, null, 0);
    }

    static RunwayProfile biweekly(long version, long balance) {
        return new RunwayProfile(version, balance, AS_OF, PayCycle.BIWEEKLY, 2_690_000, null, LocalDate.of(2019, 9, 27), 0);
    }
}
