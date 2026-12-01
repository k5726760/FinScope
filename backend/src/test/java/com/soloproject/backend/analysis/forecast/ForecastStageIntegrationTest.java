package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.importbatch.ImportBatchRepository;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.outbox.StageOutcome;

import tools.jackson.databind.JsonNode;

/**
 * FORECAST 처리기 통합 테스트 (테스트 전용 DB + WireMock 가짜 예측기). 응답은 요청으로 독립 오라클이 계산하므로, 저장된 스냅샷을
 * 오라클 값과 비교하면 Core의 요청 구성(적격 거래·관측 일수·기간)과 저장이 맞는지 드러난다.
 */
class ForecastStageIntegrationTest extends ForecastTestSupport {

    @Autowired private ImportWorker importWorker;
    @Autowired private ImportFileStorage storage;
    @Autowired private ImportBatchRepository imports;

    private Set<Long> requestedIds() {
        Set<Long> ids = new HashSet<>();
        lastRequest().get("transactions").forEach(t -> ids.add(t.get("transaction_id").longValue()));
        return ids;
    }

    private void assertSnapshotEqualsOracle(long u, String month) {
        ForecastOracle.Expected e = expectedFrom(lastRequest());
        Map<String, Object> s = snapshot(u, month);
        assertThat(s).isNotNull();
        assertThat(s.get("predicted_monthly_expense")).isEqualTo(e.predicted());
        assertThat(s.get("long_term_monthly_expense")).isEqualTo(e.longTerm());
        assertThat(s.get("fixed_monthly_total")).isEqualTo(e.fixedTotal());
        assertThat(((BigDecimal) s.get("variable_daily_average")).toPlainString()).isEqualTo(e.dailyAverage());
        assertThat(((BigDecimal) s.get("coverage_ratio")).toPlainString()).isEqualTo(e.coverage());
        assertThat(s.get("anomaly_total")).isEqualTo(e.anomalyTotal());
        assertThat(s.get("observed_days")).isEqualTo(e.observedDays());
        assertThat(s.get("low_confidence")).isEqualTo(e.lowConfidence());
        assertThat(((Number) s.get("basis_months")).intValue()).isEqualTo(3);
        JsonNode schedule = jsonMapper.readTree(s.get("fixed_schedule").toString());
        assertThat(schedule.size()).isEqualTo(e.schedule().size());
        for (int i = 0; i < schedule.size(); i++) {
            assertThat(schedule.get(i).get("name").asString()).isEqualTo(e.schedule().get(i).name());
            assertThat(schedule.get(i).get("amount").longValue()).isEqualTo(e.schedule().get(i).amount());
            assertThat(schedule.get(i).get("billing_day").intValue()).isEqualTo(e.schedule().get(i).billingDay());
        }
    }

    // ================================================================== 정상 흐름·입력 적격

    @Test
    void normalForecastSendsOnlyEligibleBasisRowsAndStoresAllFieldsIncludingV4Columns() {
        long u = user("f1@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        long fixedA = row(u, "2019-07-05", "Rent", 500_000, "FIXED", false);
        long fixedB = row(u, "2019-09-05", "Rent", 520_000, "FIXED", false);
        long variable = row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        long anomaly = row(u, "2019-08-11", "Party", 900_000, "VARIABLE", true);
        long unclassified = row(u, "2019-09-20", "Misc", 5_000, "UNCLASSIFIED", false);
        long before = row(u, "2019-06-30", "Food", 1_000, "VARIABLE", false);       // 기준 기간 밖
        long target = row(u, "2019-10-02", "Food", 1_000, "VARIABLE", false);       // 대상 월 (기준 기간 밖)
        long refunded = row(u, "2019-08-12", "Food", 7_000, "VARIABLE", false);
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);
        long card = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, is_excluded, exclusion_reason, row_fingerprint) VALUES (?, 'CSV', DATE '2019-08-01',
                    'card', 'card', 99000, 'EXPENSE', 'Credit Card Payment', TRUE, 'CARD_PAYMENT', md5('c') || md5('d'))
                RETURNING id""", Long.class, u);
        long income = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, row_fingerprint) VALUES (?, 'CSV', DATE '2019-08-01', 'pay', 'pay', 3000000,
                    'INCOME', 'Paycheck', md5('i') || md5('j')) RETURNING id""", Long.class, u);
        long deleted = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, is_excluded, exclusion_reason, deleted_at, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2019-08-02', 'del', 'del', 1500, 'EXPENSE', 'Shopping', 'VARIABLE', TRUE,
                    'MANUAL_DELETED', now(), md5('e') || md5('f')) RETURNING id""", Long.class, u);
        long e = profileEvent(u);

        assertThat(relay().runOnce().results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertThat(requestedIds()).containsExactlyInAnyOrder(fixedA, fixedB, variable, anomaly, unclassified);
        assertThat(requestedIds()).doesNotContain(before, target, refunded, card, income, deleted);
        JsonNode req = lastRequest();
        assertThat(req.get("as_of_date").asString()).isEqualTo("2019-10-15");
        assertThat(req.get("basis_start").asString()).isEqualTo("2019-07-01");
        assertThat(req.get("basis_end").asString()).isEqualTo("2019-09-30");
        assertThat(req.get("observed_days").intValue()).isEqualTo(92);
        assertThat(req.get("basis_calendar_days").intValue()).isEqualTo(92);
        assertSnapshotEqualsOracle(u, "2019-10-01");
        Map<String, Object> s = snapshot(u, "2019-10-01");
        assertThat(s.get("fixed_monthly_total")).isEqualTo(520_000L);              // 가장 최근 금액
        assertThat(s.get("anomaly_total")).isEqualTo(900_000L);
        assertThat(s.get("as_of_date").toString()).isEqualTo("2019-10-15");
        assertThat(s.get("analytics_version")).isEqualTo("rules-v4.1");
        assertThat(((Timestamp) s.get("generated_at")).toInstant()).isEqualTo(T0);
        assertThat(s.get("profile_version")).isEqualTo(0L);
        assertThat(status(e)).isEqualTo("PUBLISHED");
    }

    @Test
    void noProfileAndInsufficientObservationSkipWithoutHttpButEnoughDaysWithZeroSpendIsAValidForecast() {
        long u = user("f2@example.com");
        long e1 = event(u, Map.of("trigger", "PROFILE_UPDATED", "profile_version", 0));
        relay().runOnce();
        assertThat(status(e1)).isEqualTo("PUBLISHED");
        assertThat(server.getAllServeEvents()).isEmpty();

        profile(u, "2019-10-15");
        coverage(u, "2019-09-02", "2019-09-30");                                     // 29일
        row(u, "2019-09-10", "Food", 1000, "VARIABLE", false);
        relay().runOnce();
        long e2 = profileEvent(u);
        relay().runOnce();
        assertThat(status(e2)).isEqualTo("PUBLISHED");
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(snapshot(u, "2019-10-01")).isNull();

        long v = user("f2b@example.com");
        profile(v, "2019-10-15");
        coverage(v, "2019-09-01", "2019-09-30");                                     // 30일, 지출 없음
        profileEvent(v);
        relay().runOnce();
        Map<String, Object> s = snapshot(v, "2019-10-01");
        assertThat(s).isNotNull();
        assertThat(s.get("predicted_monthly_expense")).isEqualTo(0L);
        assertThat(s.get("long_term_monthly_expense")).isEqualTo(0L);
        assertThat(((BigDecimal) s.get("variable_daily_average")).toPlainString()).isEqualTo("0.00");
        assertThat(((BigDecimal) s.get("coverage_ratio")).toPlainString()).isEqualTo("0.33");
        assertThat(s.get("low_confidence")).isEqualTo(true);
        assertThat(lastRequest().get("observed_days").intValue()).isEqualTo(30);
    }

    @Test
    void overlappingCoverageAndManualDaysAreCountedOnceAndDaysWithoutTransactionsCount() {
        long u = user("f3@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-08-15");
        coverage(u, "2019-08-01", "2019-09-30");
        coverage(u, "2019-09-10", "2019-09-20");
        row(u, "2019-09-15", "Food", 1000, "VARIABLE", false);
        profileEvent(u);
        relay().runOnce();
        assertThat(lastRequest().get("observed_days").intValue()).isEqualTo(92);   // 118일이 아니라 92일

        long v = user("f3b@example.com");
        profile(v, "2019-10-15");
        coverage(v, "2019-08-01", "2019-08-29");                                     // 29일
        transactionService.create(v, UUID.randomUUID().toString(), new com.soloproject.backend.transaction.dto
                .CreateTransactionRequest(LocalDate.parse("2019-09-05"), "manual", 1000L, "EXPENSE", "Shopping", null));
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED' WHERE user_id = ?", v);   // 분석 완료로 간주
        profileEvent(v);
        relay().runOnce();
        assertThat(lastRequest().get("observed_days").intValue()).isEqualTo(30);   // 수동 거래일 +1
    }

    // ================================================================== 스냅샷 저장·최신성

    @Test
    void sameMonthUpsertsRefreshGeneratedAtOtherMonthsGetNewRowsAndPastAsOfIsAllowed() {
        long u = user("f4@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-04-01", "2019-09-30");
        row(u, "2019-08-10", "Food", 30000, "VARIABLE", false);
        profileEvent(u);
        relay().runOnce();
        Map<String, Object> first = snapshot(u, "2019-10-01");

        clock.set(T0.plusSeconds(3600));
        profileEvent(u);                                     // 같은 값으로 다시 예측
        relay().runOnce();
        Map<String, Object> again = snapshot(u, "2019-10-01");
        assertThat(again.get("id")).isEqualTo(first.get("id"));
        assertThat(again.get("predicted_monthly_expense")).isEqualTo(first.get("predicted_monthly_expense"));
        assertThat(((Timestamp) again.get("generated_at")).toInstant()).isEqualTo(T0.plusSeconds(3600));   // F6

        jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2019-10-28', version = version + 1 "
                + "WHERE user_id = ?", u);                   // 같은 달 안에서 기준일 변경
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01").get("as_of_date").toString()).isEqualTo("2019-10-28");
        assertThat(snapshot(u, "2019-10-01").get("profile_version")).isEqualTo(1L);

        jdbcTemplate.update("UPDATE financial_profiles SET balance_as_of = DATE '2019-08-20', version = version + 1 "
                + "WHERE user_id = ?", u);                   // 과거 달로 변경: 다른 행, 기존 행은 지우지 않는다
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-08-01")).isNotNull();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
        assertThat(lastRequest().get("basis_start").asString()).isEqualTo("2019-05-01");
    }

    @Test
    void failuresInsufficientAndOutOfRangeKeepTheExistingSnapshot() {
        long u = user("f5@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-08-10", "Food", 30000, "VARIABLE", false);
        profileEvent(u);
        relay().runOnce();
        Map<String, Object> good = snapshot(u, "2019-10-01");

        clock.set(T0.plusSeconds(60));
        int done = FORECASTER.calls.get();
        FORECASTER.failCalls = Set.of(done + 1, done + 2);   // 첫 시도·재시도 모두 500
        long e1 = profileEvent(u);
        relay().runOnce();
        assertThat(status(e1)).isEqualTo("PENDING");
        assertThat(lastError(e1)).isEqualTo("SERVER_ERROR:500");
        assertThat(retryCount(e1)).isEqualTo(1);

        FORECASTER.reset();
        FORECASTER.mutate = r -> r.put("predicted_monthly_expense", 9_007_199_254_740_992L);
        clock.set(T0.plusSeconds(600));
        relay().runOnce();
        assertThat(status(e1)).isEqualTo("DEAD");
        assertThat(lastError(e1)).isEqualTo("FORECAST_OUT_OF_RANGE:AMOUNT");

        FORECASTER.reset();
        FORECASTER.mutate = r -> r.put("analytics_version", "r".repeat(21));
        long e2 = profileEvent(u);
        relay().runOnce();
        assertThat(lastError(e2)).isEqualTo("CONTRACT_VIOLATION:ANALYTICS_VERSION_TOO_LONG");
        assertThat(status(e2)).isEqualTo("DEAD");

        FORECASTER.reset();
        FORECASTER.statusOverride = 422;
        FORECASTER.errorCode = "INSUFFICIENT_TRANSACTION_DATA";
        long e3 = profileEvent(u);
        relay().runOnce();
        assertThat(status(e3)).isEqualTo("PUBLISHED");       // 업무상 Skipped

        FORECASTER.reset();
        FORECASTER.statusOverride = 401;
        FORECASTER.errorCode = "UNAUTHORIZED";
        long e4 = profileEvent(u);
        relay().runOnce();
        assertThat(status(e4)).isEqualTo("PENDING");         // 기존 정책: 일반 실패
        assertThat(lastError(e4)).startsWith("UNAUTHORIZED");
        assertThat(retryCount(e4)).isEqualTo(1);

        Map<String, Object> after = snapshot(u, "2019-10-01");
        assertThat(after.get("generated_at")).isEqualTo(good.get("generated_at"));
        assertThat(after.get("predicted_monthly_expense")).isEqualTo(good.get("predicted_monthly_expense"));
    }

    @Test
    void corruptPayloadAndTooLargeInputAreImmediatelyDeadWithoutHttp() {
        long u = user("f6@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        long a = event(u, Map.of("trigger", "SOMETHING"));
        relay().runOnce();
        assertThat(status(a)).isEqualTo("DEAD");
        assertThat(lastError(a)).isEqualTo("PAYLOAD_INVALID:FORECAST trigger is not supported");
        assertThat(retryCount(a)).isEqualTo(1);
        for (int i = 0; i < 4; i++) {
            row(u, "2019-08-1" + i, "Food", 1000, "VARIABLE", false);
        }
        long b = profileEvent(u);
        relay(handler(client, new ForecastConfig.Limits(3, 8_000_000))).runOnce();
        assertThat(status(b)).isEqualTo("DEAD");
        assertThat(lastError(b)).isEqualTo("INPUT_TOO_LARGE:FORECAST_REQUEST");
        long c = profileEvent(u);
        relay(handler(client, new ForecastConfig.Limits(100, 1_000))).runOnce();   // 바이트 한도
        assertThat(lastError(c)).isEqualTo("INPUT_TOO_LARGE:FORECAST_REQUEST");
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(snapshot(u, "2019-10-01")).isNull();
    }

    @Test
    void anOlderSnapshotVersionGuardDiscardsAndNoBudgetAlertIsSaved() {
        long u = user("f7@example.com");
        profile(u, "2019-10-15", 3_000_000, 0);
        coverage(u, "2019-07-01", "2019-10-15");
        row(u, "2019-10-14", "Food", 2_000_000, "VARIABLE", false);   // 예산 초과 거래(대상 월)
        jdbcTemplate.update("""
                INSERT INTO monthly_pattern_snapshots (user_id, target_month, as_of_date, ledger_version, analysis_version,
                    profile_version, fixed_monthly_total, variable_daily_average, predicted_monthly_expense, basis_months,
                    observed_days, analytics_version) VALUES (?, DATE '2019-10-01', DATE '2019-10-15', 99, 0, 0, 1, 1, 1, 3,
                    92, 'old')""", u);                       // 이론상 생기지 않는 더 큰 버전 (2차 방어 확인)
        long e = profileEvent(u);
        relay().runOnce();
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(snapshot(u, "2019-10-01").get("analytics_version")).isEqualTo("old");
        assertThat(count("SELECT count(*)::int FROM alerts WHERE alert_type = 'DAILY_BUDGET_EXCEEDED'")).isZero();
    }

    // ================================================================== 미처리 분석 이벤트 (F4)

    @Test
    void pendingAnalysisSkipsWithoutHttpFutureRetryCountsDeadAndForecastsDoNot() {
        long u = user("f8@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        long cls = tx.execute(s -> {
            UUID id = recorder.record(u, "TRANSACTION", u, OutboxEventType.ClassificationRequested,
                    Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(1), "affected", List.of()));
            return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
        });
        jdbcTemplate.update("UPDATE outbox_events SET next_retry_at = now() + interval '1 hour' WHERE id = ?", cls);
        long e = profileEvent(u);
        relay().runOnce();                                   // 처리기는 FORECAST만: CLASSIFY는 선점되지 않는다
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(retryCount(e)).isZero();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(snapshot(u, "2019-10-01")).isNull();

        jdbcTemplate.update("UPDATE outbox_events SET status = 'DEAD' WHERE id = ?", cls);   // DEAD는 막지 않는다 (한계)
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
    }

    /** 분석 단계를 흉내 내는 처리기: CLASSIFY → ANOMALY → FORECAST(ANOMALY_CHECKED) */
    private static final class PassThrough implements StageHandler<Object, Object> {
        private final OutboxEventType type;

        PassThrough(OutboxEventType type) {
            this.type = type;
        }

        @Override
        public OutboxEventType type() {
            return type;
        }

        @Override
        public Object prepare(ClaimedEvent event) {
            return "";
        }

        @Override
        public Object call(ClaimedEvent event, Object input, Lease lease) {
            return "";
        }

        @Override
        public StageOutcome apply(ClaimedEvent event, Object input, Object result) {
            if (type == OutboxEventType.ClassificationRequested) {
                return StageOutcome.completedWith(new StageOutcome.NextEvent(OutboxEventType.AnomalyCheckRequested,
                        "TRANSACTION", 1, Map.of("trigger", "CLASSIFIED")));
            }
            return StageOutcome.completedWith(new StageOutcome.NextEvent(OutboxEventType.ForecastRequested, "TRANSACTION", 1,
                    Map.of("trigger", "ANOMALY_CHECKED", "source_trigger", "MANUAL_CREATED",
                            "source_event_id", event.eventId().toString(), "analyzed_ledger_version", 0,
                            "analysis_version_after", 0, "changed_count", 0)));
        }
    }

    @Test
    void aSkippedProfileForecastIsFollowedByThePipelinesOwnForecastAfterAnalysisCompletes() {
        long u = user("f9@example.com");
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        row(u, "2019-08-10", "Food", 30000, "VARIABLE", false);
        long profileForecast = profileEvent(u);              // id가 작아 먼저 처리된다
        tx.execute(s -> recorder.record(u, "TRANSACTION", u, OutboxEventType.ClassificationRequested, Map.of()));
        OutboxRelay r = relay(handler(), new PassThrough(OutboxEventType.ClassificationRequested),
                new PassThrough(OutboxEventType.AnomalyCheckRequested));
        drain(r);
        assertThat(status(profileForecast)).isEqualTo("PUBLISHED");
        assertThat(FORECASTER.calls.get()).isEqualTo(1);     // 프로필 FORECAST는 건너뛰고, 파이프라인 끝의 FORECAST만 예측
        assertThat(lastRequest().get("profile_version").longValue()).isZero();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status <> 'PUBLISHED'")).isZero();
    }

    // ================================================================== 알림

    @Test
    void budgetAlertsUseActualVariableSpendTheSevenDayWindowAndTheTargetMonthBudget() {
        long u = user("g1@example.com");
        // 예산: (3,100,000 − 고정비 0 − 저축 0) ÷ 31(10월) = 100,000
        profile(u, "2019-10-03", 3_100_000, 0);
        coverage(u, "2019-07-01", "2019-10-03");
        row(u, "2019-09-26", "Food", 500_000, "VARIABLE", false);   // 기준일 − 7일: 범위 밖
        row(u, "2019-09-27", "Food", 100_001, "VARIABLE", false);   // 기준일 − 6일(9월): 10월 예산 적용
        row(u, "2019-09-28", "Food", 100_000, "VARIABLE", false);   // 같음: 만들지 않는다
        row(u, "2019-09-29", "Food", 60_000, "VARIABLE", false);
        row(u, "2019-09-29", "Party", 50_000, "VARIABLE", true);    // 이상 지출도 실제 지출이라 합계에 포함 → 110,000
        long refunded = row(u, "2019-09-30", "Food", 900_000, "VARIABLE", false);
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);                                    // 집계 제외: 포함하지 않는다
        row(u, "2019-10-03", "Rent", 900_000, "FIXED", false);       // 고정비: 일일 VARIABLE 합계에 넣지 않는다
        row(u, "2019-10-04", "Food", 900_000, "VARIABLE", false);    // 기준일 뒤
        profileEvent(u);
        relay().runOnce();
        List<Map<String, Object>> alerts = jdbcTemplate.queryForList("""
                SELECT alert_date::text AS d, payload::text AS p, message FROM alerts
                 WHERE alert_type = 'DAILY_BUDGET_EXCEEDED' ORDER BY alert_date""");
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27", "2019-09-29");
        JsonNode p = jsonMapper.readTree((String) alerts.getFirst().get("p"));
        assertThat(p.get("spent").longValue()).isEqualTo(100_001);
        assertThat(p.get("budget").longValue()).isEqualTo(100_000);
        assertThat(p.get("over").longValue()).isEqualTo(1);
        assertThat((String) alerts.getFirst().get("message")).doesNotContain("Food");

        profileEvent(u);                                     // 다시 예측: 같은 날 두 번째 알림은 없다
        relay().runOnce();
        assertThat(count("SELECT count(*)::int FROM alerts WHERE alert_type = 'DAILY_BUDGET_EXCEEDED'")).isEqualTo(2);
    }

    @Test
    void zeroBudgetCreatesNoBudgetAlerts() {
        long u = user("g2@example.com");
        profile(u, "2019-10-03", 100_000, 200_000);                  // 저축 목표가 급여보다 크다 → 예산 0
        coverage(u, "2019-07-01", "2019-10-03");
        row(u, "2019-10-01", "Food", 900_000, "VARIABLE", false);
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
        assertThat(count("SELECT count(*)::int FROM alerts")).isZero();
    }

    @Test
    void forecastApplyBackfillsMissingAnomalyAlertsEvenWhenTheForecastIsSkippedForInsufficientData() {
        long u = user("g3@example.com");
        profile(u, "2019-10-10");
        long inWindow = row(u, "2019-10-05", "Party", 90_000, "VARIABLE", true);
        long outside = row(u, "2019-10-02", "Party", 90_000, "VARIABLE", true);
        long fixed = row(u, "2019-10-06", "Rent", 90_000, "FIXED", false);
        profileEvent(u);                                     // 수집 기간 없음 → 관측 0일
        relay().runOnce();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(jdbcTemplate.queryForList("SELECT transaction_id FROM alerts", Long.class)).containsExactly(inWindow);
        assertThat(jdbcTemplate.queryForObject("SELECT alert_date::text FROM alerts", String.class)).isEqualTo("2019-10-05");
        assertThat(jdbcTemplate.queryForList("SELECT transaction_id FROM alerts", Long.class)).doesNotContain(outside, fixed);
        profileEvent(u);
        relay().runOnce();
        assertThat(count("SELECT count(*)::int FROM alerts")).isEqualTo(1);   // 중복 없음
    }

    @Test
    void budgetSpendBeyondTheSafeRangeRollsBackTheSnapshotAndAlertsTogether() {
        long u = user("g4@example.com");
        profile(u, "2019-10-03", 3_100_000, 0);
        coverage(u, "2019-07-01", "2019-10-03");
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, 'CSV', DATE '2019-10-02', 'big', 'big', 999999999999, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT',
                       md5(g::text || 'x') || md5(g::text) FROM generate_series(1, 9008) g""", u);   // 합계 > 2^53 − 1
        row(u, "2019-10-01", "Food", 200_000, "VARIABLE", false);
        long e = profileEvent(u);
        relay().runOnce();
        assertThat(status(e)).isEqualTo("DEAD");
        assertThat(lastError(e)).isEqualTo("FORECAST_OUT_OF_RANGE:BUDGET_SPENT");
        assertThat(snapshot(u, "2019-10-01")).isNull();      // 스냅샷도 함께 롤백
        assertThat(count("SELECT count(*)::int FROM alerts")).isZero();
    }

    // ================================================================== P3 회귀: 전부 중복 CSV

    @Test
    void anAllDuplicateCsvCreatesNoEventAndLeavesTheSnapshotUntouched() throws Exception {
        long u = user("h1@example.com");
        String csv = "이용일자,카드명,가맹점명,이용금액,업종,취소여부\n" + "2019-08-01,카드A,가게,10000,일반음식점,N\n"
                + "2019-09-30,카드A,식당,20000,일반음식점,N\n";
        String file = storage.write(csv.getBytes(StandardCharsets.UTF_8));
        clock.set(java.time.Instant.parse("2019-10-20T03:00:00Z"));
        imports.insertPending(u, "DOMESTIC_CARD", "a.csv", "a".repeat(64), null, file, clock.instant());
        importWorker.drain();
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED' WHERE user_id = ?", u);   // 분석 완료로 간주
        jdbcTemplate.update("UPDATE transactions SET expense_type = 'VARIABLE' WHERE user_id = ?", u);
        coverage(u, "2019-07-01", "2019-09-30");
        profile(u, "2019-10-15");
        profileEvent(u);
        relay().runOnce();
        Map<String, Object> before = snapshot(u, "2019-10-01");
        int events = count("SELECT count(*)::int FROM outbox_events");
        long ledger = jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, u);

        String again = storage.write(csv.getBytes(StandardCharsets.UTF_8));
        imports.insertPending(u, "DOMESTIC_CARD", "b.csv", "b".repeat(64), null, again, clock.instant());
        clock.set(clock.instant().plusSeconds(3600));
        importWorker.drain();
        drain(relay());
        storage.deleteQuietly(file);
        storage.deleteQuietly(again);
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isEqualTo(events);
        assertThat(jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, u)).isEqualTo(ledger);
        assertThat(snapshot(u, "2019-10-01").get("generated_at")).isEqualTo(before.get("generated_at"));
    }
}
