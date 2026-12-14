package com.soloproject.backend.analysis.forecast;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * FORECAST prepare 결과: 하나의 읽기 스냅샷(REPEATABLE READ)에서 만든 입력 (P5 5-6).
 *
 * @param ledgerVersion   prepare 때 {@code users.ledger_version}
 * @param analysisVersion prepare 때 {@code users.analysis_version}
 * @param profile         prepare 때 프로필 (없으면 null)
 * @param skipReason      HTTP 없이 끝낼 이유(PROFILE_REQUIRED·PIPELINE_PENDING·INSUFFICIENT_TRANSACTION_DATA), 없으면 null
 * @param period          기준 기간 (프로필이 없으면 null)
 * @param request         Analytics 요청 (건너뛰면 null)
 */
public record ForecastInput(long userId, long ledgerVersion, long analysisVersion, Profile profile, String skipReason,
                            Period period, ForecastRequest request, Source source, Stats stats) {

    /** 예측·예산에 쓰는 프로필 값. {@code expectedMonthlyIncome}은 IRREGULAR의 예상 월 소득(없으면 null, PX X12) */
    public record Profile(long version, LocalDate balanceAsOf, PayCycle payCycle, long payAmount, long targetSavings,
                          WorkDays workDays, Long expectedMonthlyIncome) {
    }

    /**
     * 기준 기간 (SPEC §3.B): 대상 월 = as_of가 속한 달, 기준 기간 = 그 전에 마감된 {@link ForecastConfig#BASIS_MONTHS}개월.
     */
    public record Period(LocalDate asOfDate, YearMonth targetMonth, LocalDate basisStart, LocalDate basisEnd,
                         int basisCalendarDays, int observedDays) {

        public static Period of(LocalDate asOf, int observedDays) {
            YearMonth target = YearMonth.from(asOf);
            LocalDate basisEnd = target.atDay(1).minusDays(1);
            LocalDate basisStart = target.minusMonths(ForecastConfig.BASIS_MONTHS).atDay(1);
            int days = (int) (basisEnd.toEpochDay() - basisStart.toEpochDay() + 1);
            return new Period(asOf, target, basisStart, basisEnd, days, observedDays);
        }
    }

    /** 원래 이벤트 정보 (로그·진단용) */
    public record Source(String trigger, String sourceTrigger, String sourceEventId, Map<String, Object> diagnostics) {

        public Source {
            diagnostics = Collections.unmodifiableMap(new LinkedHashMap<>(diagnostics));
        }
    }

    /** 측정·로그용 숫자 */
    public record Stats(int transactionCount, long estimatedBytes, long readMillis) {
    }
}
