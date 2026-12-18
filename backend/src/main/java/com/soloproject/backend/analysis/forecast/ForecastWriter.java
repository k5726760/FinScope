package com.soloproject.backend.analysis.forecast;

import java.math.BigInteger;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.outbox.StageOutcome;
import com.soloproject.backend.profile.domain.BudgetIncome;
import com.soloproject.backend.user.UserRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * FORECAST 결과 저장 (P5 5-6, SPEC §3.0 예측 단계 저장·§3.F·§4). relay 저장 트랜잭션 안에서 outbox 행의 소유를 확인한
 * <b>뒤에만</b> 부른다(⓪은 relay). 잠금 순서: ① users {@code FOR SHARE} → ② financial_profiles {@code FOR SHARE} → ④ 알림·스냅샷.
 * <ol>
 *   <li>이상 지출 알림 보강(F8·F10): 프로필이 있고 끝나지 않은 분석 단계가 없으면 현재 상태로 보강한다. 예측 결과와 무관하다
 *       (데이터 부족·버전 불일치여도 한다, 오래된 응답은 근거로 쓰지 않는다).</li>
 *   <li>건너뛴 입력(프로필 없음·분석 대기·관측 부족)이나 Analytics 422 → {@link StageOutcome.Skipped}. 스냅샷·예산 알림 없음.</li>
 *   <li>세 데이터 버전(ledger·analysis·profile)이 prepare 때와 다르거나 분석 단계가 새로 대기 중이면 {@link StageOutcome.Discarded}.</li>
 *   <li>스냅샷 upsert(F5·F6): 같은 사용자·대상 월이면 갱신, 세 버전을 각각 기존 값 이상일 때만. 막히면 Discarded(예산 알림 없음).
 *       같은 결과라도 실제로 다시 예측했으므로 {@code generated_at}을 갱신한다.</li>
 *   <li>일일 예산 초과 알림(F9): 예산 &gt; 0, [기준일 − 6일, 기준일]의 날짜별 실제 VARIABLE 지출(이상 지출 포함, 집계 제외 제외) &gt; 예산.</li>
 * </ol>
 * 하나라도 실패하면 relay가 전부 롤백한다(스냅샷·알림·PUBLISHED). JPA 엔티티는 읽지 않는다.
 */
@Component
public class ForecastWriter {

    private static final Logger log = LoggerFactory.getLogger(ForecastWriter.class);
    public static final int ALERT_DAYS_BEFORE = 6;

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final ForecastInputReader reader;
    private final PendingAnalysis pending;
    private final AnomalyAlertBackfill backfill;
    private final BudgetAlertWriter budgetAlerts;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public ForecastWriter(JdbcTemplate jdbc, UserRepository users, ForecastInputReader reader, PendingAnalysis pending,
                          AnomalyAlertBackfill backfill, BudgetAlertWriter budgetAlerts, JsonMapper jsonMapper,
                          Clock clock) {
        this.jdbc = jdbc;
        this.users = users;
        this.reader = reader;
        this.pending = pending;
        this.backfill = backfill;
        this.budgetAlerts = budgetAlerts;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    StageOutcome apply(ClaimedEvent event, ForecastInput input, ForecastResults results) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ForecastWriter.apply needs the relay save transaction");
        }
        long userId = event.userId();
        users.lockForShare(userId).orElseThrow(() -> new IllegalStateException("user missing"));          // ①
        ForecastInput.Profile profile = reader.profile(userId, true);                                     // ②
        long ledger = users.ledgerVersion(userId);
        long analysis = users.analysisVersion(userId);
        boolean waiting = pending.exists(userId);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        int backfilled = profile != null && !waiting ? backfill.fill(userId, profile.balanceAsOf(), now) : 0;   // ④

        if (input.skipReason() != null) {
            log.info("forecast skipped eventId={} reason={} backfilledAlerts={}", event.eventId(), input.skipReason(),
                    backfilled);
            return new StageOutcome.Skipped(input.skipReason());
        }
        if (results.analyticsInsufficient()) {
            return new StageOutcome.Skipped("INSUFFICIENT_TRANSACTION_DATA");
        }
        ForecastResponse r = results.response();
        if (r == null) {
            throw new IllegalStateException("forecast result missing");
        }
        if (profile == null || ledger != input.ledgerVersion() || analysis != input.analysisVersion()
                || profile.version() != input.profile().version()) {
            return new StageOutcome.Discarded("VERSION_CHANGED");                                          // F3
        }
        if (waiting) {
            return new StageOutcome.Discarded("PIPELINE_PENDING");                                         // F4
        }
        if (!upsertSnapshot(userId, input, r, now)) {
            return new StageOutcome.Discarded("SNAPSHOT_NEWER");                                           // F5
        }
        int budget = budgetAlerts(userId, input, r, now);
        log.info("forecast saved eventId={} targetMonth={} backfilledAlerts={} budgetAlerts={}", event.eventId(),
                input.period().targetMonth(), backfilled, budget);
        return StageOutcome.completed();
    }

    /** @return 저장(INSERT 또는 UPDATE)됐으면 true. 기존 스냅샷의 버전이 하나라도 더 크면 false */
    boolean upsertSnapshot(long userId, ForecastInput input, ForecastResponse r, Instant now) {
        List<Map<String, Object>> schedule = new ArrayList<>();
        for (ForecastResponse.FixedScheduleItem i : r.fixedSchedule()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", i.name());
            m.put("amount", i.amount().longValueExact());
            m.put("billing_day", i.billingDay());
            schedule.add(m);
        }
        ForecastInput.Period p = input.period();
        List<Long> ids = jdbc.query("""
                INSERT INTO monthly_pattern_snapshots AS s (user_id, target_month, as_of_date, ledger_version,
                    analysis_version, profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense,
                    fixed_schedule, anomaly_total, basis_months, observed_days, low_confidence, analytics_version,
                    generated_at, long_term_monthly_expense, coverage_ratio)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, target_month) DO UPDATE SET
                    as_of_date = EXCLUDED.as_of_date, ledger_version = EXCLUDED.ledger_version,
                    analysis_version = EXCLUDED.analysis_version, profile_version = EXCLUDED.profile_version,
                    fixed_monthly_total = EXCLUDED.fixed_monthly_total,
                    variable_daily_average = EXCLUDED.variable_daily_average,
                    predicted_monthly_expense = EXCLUDED.predicted_monthly_expense,
                    fixed_schedule = EXCLUDED.fixed_schedule, anomaly_total = EXCLUDED.anomaly_total,
                    basis_months = EXCLUDED.basis_months, observed_days = EXCLUDED.observed_days,
                    low_confidence = EXCLUDED.low_confidence, analytics_version = EXCLUDED.analytics_version,
                    generated_at = EXCLUDED.generated_at,
                    long_term_monthly_expense = EXCLUDED.long_term_monthly_expense,
                    coverage_ratio = EXCLUDED.coverage_ratio
                 WHERE EXCLUDED.ledger_version >= s.ledger_version AND EXCLUDED.analysis_version >= s.analysis_version
                   AND EXCLUDED.profile_version >= s.profile_version
                RETURNING s.id""", (rs, n) -> rs.getLong(1),
                userId, Date.valueOf(p.targetMonth().atDay(1)), Date.valueOf(p.asOfDate()), input.ledgerVersion(),
                input.analysisVersion(), input.profile().version(), r.fixedMonthlyTotal().longValueExact(),
                r.variableDailyAverage(), r.predictedMonthlyExpense().longValueExact(),
                jsonMapper.writeValueAsString(schedule), r.anomalyTotal().longValueExact(), ForecastConfig.BASIS_MONTHS,
                r.observedDays(), r.lowConfidence(), r.analyticsVersion(), Timestamp.from(now),
                r.longTermMonthlyExpense().longValueExact(), r.coverageRatio());
        if (ids.size() > 1) {
            throw new IllegalStateException("snapshot upsert touched more than one row");
        }
        return ids.size() == 1;
    }

    /** 일일 예산 초과 알림 (SPEC §3.F). @return 새로 만든 건수 */
    private int budgetAlerts(long userId, ForecastInput input, ForecastResponse r, Instant now) {
        ForecastInput.Profile pf = input.profile();
        // 예산 기준 소득: 확정 환산 월 소득, IRREGULAR는 예상 월 소득이 있으면 그 값 (PX X12 R23)
        BudgetIncome income = BudgetIncome.of(pf.payCycle(), pf.payAmount(), pf.workDays(), pf.expectedMonthlyIncome());
        long budget = DailyBudget.daily(income, r.fixedMonthlyTotal(), pf.targetSavings(), input.period().targetMonth());
        if (budget <= 0) {
            return 0;   // 이미 적자: 매일 알림이 생기므로 만들지 않는다 (런웨이 상태로 안내)
        }
        LocalDate end = pf.balanceAsOf();
        List<Object[]> days = jdbc.query("""
                SELECT t.transacted_on, sum(t.amount_krw) FROM transactions t
                 WHERE t.user_id = ? AND t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE
                   AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE' AND t.transacted_on BETWEEN ? AND ?
                 GROUP BY t.transacted_on ORDER BY t.transacted_on""",
                (rs, n) -> new Object[] {rs.getObject(1, LocalDate.class), rs.getBigDecimal(2).toBigIntegerExact()},
                userId, Date.valueOf(end.minusDays(ALERT_DAYS_BEFORE)), Date.valueOf(end));
        int created = 0;
        for (Object[] d : days) {
            BigInteger spent = (BigInteger) d[1];
            if (spent.compareTo(ForecastResponse.MAX_SAFE_INTEGER) > 0) {
                throw new StageFailure(OutboxErrorCode.FORECAST_OUT_OF_RANGE, "BUDGET_SPENT");
            }
            if (spent.compareTo(BigInteger.valueOf(budget)) > 0) {   // 같으면 만들지 않는다
                created += budgetAlerts.insert(userId, (LocalDate) d[0], spent.longValueExact(), budget, income.basis(), now);
            }
        }
        return created;
    }
}
