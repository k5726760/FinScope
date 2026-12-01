package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.money.MoneyRounding;

import tools.jackson.databind.JsonNode;

/**
 * 폴백 2단계 스냅샷 선택 (SPEC §1.4·§4, P5 5-7 D3~D6). 순수 Java: DB에서 읽은 행을 받아 검사·선택만 한다.
 * <ol>
 *   <li>요청 대상 월의 유효한 스냅샷 → 없거나 쓸 수 없으면</li>
 *   <li>정확히 1개월 전 대상 월의 유효한 스냅샷 → 없으면 선택 없음(호출자가 SIMPLE_AVERAGE로).</li>
 * </ol>
 * 2개월 이상 이전·미래 대상 월은 후보로도 보지 않는다. 유효 조건(하나라도 어기면 그 행만 제외, 보정하지 않음):
 * <ul>
 *   <li>V4 두 값({@code long_term_monthly_expense}·{@code coverage_ratio})이 있음 (V4 이전 행 제외, 복원·추정 없음, D4)</li>
 *   <li>{@code generated_at ≤ now} 이고 {@code now − generated_at ≤ 35일}: 정확히 35일 유효, 1µs라도 넘으면 제외, 미래 제외(허용 오차 없음, D6)</li>
 *   <li>세 버전이 각각 지금 버전 이하 (하나라도 크면 비정상, D5). 오래된 버전은 degraded로 허용한다</li>
 *   <li>모든 공개 필드가 계약 범위 안: 금액 0 ~ 2^53 − 1, 일평균·수집 비율 소수 2자리, 관측 일수, 기준 개월 수, 분석 버전 길이,
 *       고정비 일정 JSON(이름·금액 1 ~ 999,999,999,999·결제일 1~31)</li>
 * </ul>
 * {@code now}는 호출자가 앱 Clock을 마이크로초로 잘라 넘긴다(PostgreSQL TIMESTAMPTZ 정밀도, 5-6 저장과 같음).
 */
public final class SnapshotSelector {

    /** 스냅샷 유효 기간 (SPEC §4) */
    public static final Duration VALIDITY = Duration.ofDays(35);

    /** 행을 제외한 이유 (로그·테스트용) */
    public enum Rejection {
        LEGACY_INCOMPLETE, FUTURE_GENERATED_AT, EXPIRED, VERSION_AHEAD, INVALID_VALUES
    }

    /** DB 행 그대로 (NULL 가능 컬럼은 래퍼 타입) */
    public record Candidate(long id, LocalDate targetMonth, LocalDate asOfDate, long ledgerVersion,
                            long analysisVersion, long profileVersion, Long fixedMonthlyTotal,
                            BigDecimal variableDailyAverage, Long predictedMonthlyExpense, JsonNode fixedSchedule,
                            Long anomalyTotal, Integer basisMonths, Integer observedDays, Boolean lowConfidence,
                            String analyticsVersion, Instant generatedAt, Long longTermMonthlyExpense,
                            BigDecimal coverageRatio) {

        ForecastView.DataVersions versions() {
            return new ForecastView.DataVersions(ledgerVersion, analysisVersion, profileVersion);
        }
    }

    /** 고른 행과 그 행의 고정비 일정 (검사를 통과한 값) */
    public record Chosen(Candidate row, List<ForecastView.FixedItem> schedule) {
    }

    /** @param rejected 검사한 행 중 제외한 것 (대상 월 → 이유) */
    public record Selection(Chosen chosen, Map<YearMonth, Rejection> rejected) {
    }

    private SnapshotSelector() {
    }

    /**
     * @param rows      같은 사용자의 요청 대상 월·직전 대상 월 행 (다른 달 행은 무시한다)
     * @param requested 요청 대상 월 (지금 프로필 기준일의 달)
     * @param current   지금 데이터 버전
     */
    public static Selection select(List<Candidate> rows, YearMonth requested, ForecastView.DataVersions current,
                                   Instant now) {
        Map<YearMonth, Rejection> rejected = new LinkedHashMap<>();
        for (YearMonth month : List.of(requested, requested.minusMonths(1))) {
            for (Candidate c : rows) {
                if (!YearMonth.from(c.targetMonth()).equals(month) || c.targetMonth().getDayOfMonth() != 1) {
                    continue;
                }
                List<ForecastView.FixedItem> schedule = new ArrayList<>();
                Rejection r = check(c, current, now, schedule);
                if (r == null) {
                    return new Selection(new Chosen(c, schedule), rejected);
                }
                rejected.put(month, r);
            }
        }
        return new Selection(null, rejected);
    }

    /** @return 제외 이유, 쓸 수 있으면 null ({@code scheduleOut}에 일정을 채운다) */
    static Rejection check(Candidate c, ForecastView.DataVersions current, Instant now,
                           List<ForecastView.FixedItem> scheduleOut) {
        if (c.longTermMonthlyExpense() == null || c.coverageRatio() == null) {
            return Rejection.LEGACY_INCOMPLETE;
        }
        if (c.generatedAt() == null) {
            return Rejection.INVALID_VALUES;
        }
        if (c.generatedAt().isAfter(now)) {
            return Rejection.FUTURE_GENERATED_AT;
        }
        if (Duration.between(c.generatedAt(), now).compareTo(VALIDITY) > 0) {
            return Rejection.EXPIRED;
        }
        ForecastView.DataVersions v = c.versions();
        if (v.ledger() < 0 || v.analysis() < 0 || v.profile() < 0) {
            return Rejection.INVALID_VALUES;
        }
        if (v.anyAhead(current)) {
            return Rejection.VERSION_AHEAD;
        }
        return validValues(c, scheduleOut) ? null : Rejection.INVALID_VALUES;
    }

    private static boolean validValues(Candidate c, List<ForecastView.FixedItem> scheduleOut) {
        YearMonth target = YearMonth.from(c.targetMonth());
        if (c.asOfDate() == null || !YearMonth.from(c.asOfDate()).equals(target)) {
            return false;
        }
        if (c.basisMonths() == null || c.basisMonths() != ForecastConfig.BASIS_MONTHS) {
            return false;
        }
        ForecastInput.Period basis = ForecastInput.Period.of(c.asOfDate(), 0);
        if (c.observedDays() == null || c.observedDays() < ForecastStageHandler.MIN_OBSERVED_DAYS
                || c.observedDays() > basis.basisCalendarDays()) {
            return false;
        }
        for (Long amount : new Long[] {c.fixedMonthlyTotal(), c.predictedMonthlyExpense(), c.anomalyTotal(),
                c.longTermMonthlyExpense()}) {
            if (!safe(amount)) {
                return false;
            }
        }
        BigDecimal avg = c.variableDailyAverage();
        if (avg == null || avg.signum() < 0 || avg.scale() != 2
                || avg.precision() - avg.scale() > ForecastResponseChecks.DAILY_AVERAGE_INTEGER_DIGITS) {
            return false;
        }
        BigDecimal cov = c.coverageRatio();
        if (cov.signum() < 0 || cov.compareTo(BigDecimal.ONE) > 0 || cov.scale() != 2) {
            return false;
        }
        String av = c.analyticsVersion();
        if (c.lowConfidence() == null || av == null || av.isBlank()
                || av.codePointCount(0, av.length()) > ForecastResponseChecks.ANALYTICS_VERSION_MAX) {
            return false;
        }
        return schedule(c.fixedSchedule(), scheduleOut);
    }

    private static boolean safe(Long amount) {
        return amount != null && amount >= 0
                && BigInteger.valueOf(amount).compareTo(ForecastResponse.MAX_SAFE_INTEGER) <= 0;
    }

    /** ForecastWriter가 쓰는 형식 {@code [{name, amount, billing_day}]}만 받는다 */
    private static boolean schedule(JsonNode s, List<ForecastView.FixedItem> out) {
        if (s == null || !s.isArray()) {
            return false;
        }
        for (JsonNode item : s) {
            if (!item.isObject() || item.size() != 3) {
                return false;
            }
            JsonNode name = item.get("name");
            JsonNode amount = item.get("amount");
            JsonNode day = item.get("billing_day");
            if (name == null || !name.isString() || name.asString().isEmpty()) {
                return false;
            }
            if (amount == null || !amount.isIntegralNumber() || !amount.canConvertToLong() || amount.longValue() < 1
                    || amount.longValue() > MoneyRounding.MAX_INPUT_AMOUNT) {
                return false;
            }
            if (day == null || !day.isIntegralNumber() || !day.canConvertToInt() || day.intValue() < 1
                    || day.intValue() > 31) {
                return false;
            }
            out.add(new ForecastView.FixedItem(name.asString(), amount.longValue(), day.intValue()));
        }
        return true;
    }
}
