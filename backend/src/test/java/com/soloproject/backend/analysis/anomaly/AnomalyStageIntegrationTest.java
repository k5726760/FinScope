package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ANOMALY 처리기 통합 테스트 (테스트 전용 DB + WireMock 가짜 판정기). 판정 결과는 {@link AnomalyTestSupport.FakeDetector}가
 * 받은 요청으로 계산하므로, 저장값을 "현재 원장 전체 재계산"(테스트 오라클)과 비교하면 대상·기준 분포 선정이 맞는지 드러난다.
 */
class AnomalyStageIntegrationTest extends AnomalyTestSupport {

    private static Map<String, Object> classified(String sourceTrigger, List<Long> ids, List<Map<String, Object>> affected) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("trigger", "CLASSIFIED");
        p.put("source_trigger", sourceTrigger);
        p.put("source_event_id", UUID.randomUUID().toString());
        p.put("transaction_ids", ids);
        p.put("affected", affected);
        p.put("classified_ledger_version", 0);
        return p;
    }

    private Set<Long> requestedTargets() {
        Set<Long> out = new HashSet<>();
        DETECTOR.requests.forEach(r -> r.get("targets").forEach(t -> out.add(t.get("transaction_id").longValue())));
        return out;
    }

    private Set<Long> requestedAll() {
        Set<Long> out = requestedTargets();
        DETECTOR.requests.forEach(r -> r.get("baseline").forEach(t -> out.add(t.get("transaction_id").longValue())));
        return out;
    }

    private void assertMatchesFullRecompute(long u, Iterable<Long> ids) {
        Map<Long, Judgement> expected = fullRecompute(u);
        for (long id : ids) {
            assertThat(stored(id)).as("tx %d", id).isEqualTo(expected.get(id).stored());
        }
    }

    private int bulk(long userId, String from, int days, int count, String category) {
        return jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                SELECT ?, 'CSV', ?::date + (g % ?), 'bulk', 'bulk', 1000 + (g % 50), 'EXPENSE', ?, 'VARIABLE', 'DEFAULT',
                       md5(random()::text || g) || md5(clock_timestamp()::text || g)
                  FROM generate_series(1, ?) g""", userId, LocalDate.parse(from), days, category, count);
    }

    // ================================================================== 기본 흐름·알림·버전

    @Test
    void newVariableExpenseIsJudgedSavedWithVersionsAlertAndForecast() {
        long u = user("a1@example.com");
        profile(u, "2019-10-01");
        List<Long> base = series(u, "2019-06-01", 20, "Restaurants");
        long t = row(u, "2019-09-28", "Restaurants", 50000, "VARIABLE");
        Map<String, Object> payload = classified("MANUAL_CREATED", List.of(t), List.of(affected("Restaurants", "2019-09-28")));
        long e = event(u, payload);

        assertThat(relay().runOnce().results()).containsExactly(OutboxRelay.Result.PUBLISHED);

        assertThat(requestedTargets()).containsExactly(t);   // (Restaurants, 09-28)의 영향은 09-29부터: 기준 분포 행은 대상 아님
        assertThat(requestedAll()).containsAll(base);
        Map<String, Object> row = tx(t);
        assertThat(row.get("is_anomaly")).isEqualTo(true);
        assertThat(row.get("anomaly_reason")).isEqualTo("Z_SCORE");
        assertMatchesFullRecompute(u, List.of(t));
        assertThat(row.get("version")).isEqualTo(1L);
        assertThat(((Timestamp) row.get("anomaly_checked_at")).toInstant()).isEqualTo(T0);
        assertThat(analysis(u)).isEqualTo(1);
        assertThat(ledger(u)).isZero();
        assertThat(count("SELECT version::int FROM financial_profiles WHERE user_id = ?", u)).isZero();

        Map<String, Object> alert = jdbcTemplate.queryForMap("SELECT * FROM alerts WHERE user_id = ?", u);
        assertThat(alert.get("alert_type")).isEqualTo("ANOMALY_DETECTED");
        assertThat(alert.get("message")).isEqualTo("이상 지출이 감지되었습니다: Restaurants 50,000원");
        assertThat(alert.get("alert_date").toString()).isEqualTo("2019-09-28");
        assertThat(((Timestamp) alert.get("created_at")).toInstant()).isEqualTo(T0);
        JsonNode ap = jsonMapper.readTree(jdbcTemplate.queryForObject("SELECT payload::text FROM alerts WHERE user_id = ?",
                String.class, u));
        assertThat(ap.get("transaction_id").longValue()).isEqualTo(t);
        assertThat(ap.get("amount_krw").longValue()).isEqualTo(50000);
        assertThat(ap.get("anomaly_score").asString()).isEqualTo(stored(t).score());
        assertThat(ap.has("description")).isFalse();

        JsonNode f = forecastPayload();
        assertThat(f.get("trigger").asString()).isEqualTo("ANOMALY_CHECKED");
        assertThat(f.get("source_trigger").asString()).isEqualTo("MANUAL_CREATED");
        assertThat(f.get("source_event_id").asString()).isEqualTo(payload.get("source_event_id"));
        assertThat(f.get("analyzed_ledger_version").longValue()).isZero();
        assertThat(f.get("analysis_version_after").longValue()).isEqualTo(1);
        assertThat(f.get("changed_count").intValue()).isEqualTo(1);
        String eventId = jdbcTemplate.queryForObject("SELECT event_id::text FROM outbox_events WHERE id = ?", String.class, e);
        assertThat(f.get("_relay").get("parent_event_id").asString()).isEqualTo(eventId);
        assertThat(status(e)).isEqualTo("PUBLISHED");
    }

    @Test
    void sameResultWritesNothingKeepsCheckedAtAndVersionsButStillRecordsForecast() {
        long u = user("a2@example.com");
        series(u, "2019-06-01", 15, "Groceries");
        long t = row(u, "2019-09-01", "Groceries", 1100, "VARIABLE");
        Map<String, Object> p = classified("MANUAL_CREATED", List.of(t), List.of());
        event(u, p);
        relay().runOnce();
        Map<String, Object> first = tx(t);
        long analysisAfterFirst = analysis(u);
        clock.set(T0.plusSeconds(3600));
        event(u, p);
        relay().runOnce();
        Map<String, Object> second = tx(t);
        assertThat(second.get("version")).isEqualTo(first.get("version"));
        assertThat(second.get("anomaly_checked_at")).isEqualTo(first.get("anomaly_checked_at"));   // K2
        assertThat(second.get("updated_at")).isEqualTo(first.get("updated_at"));
        assertThat(analysis(u)).isEqualTo(analysisAfterFirst);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isEqualTo(2);
        assertThat(forecastPayload().get("changed_count").intValue()).isZero();
    }

    @Test
    void negativeInsufficientZeroVarianceAndLargeScoresAreStoredExactly() {
        long u = user("a3@example.com");
        series(u, "2019-05-01", 10, "Shopping");
        long negative = row(u, "2019-06-01", "Shopping", 1, "VARIABLE");
        series(u, "2019-05-01", 9, "Groceries");
        long insufficient = row(u, "2019-06-01", "Groceries", 99999, "VARIABLE");
        for (int i = 0; i < 10; i++) {
            row(u, LocalDate.parse("2019-05-01").plusDays(i).toString(), "Gas & Fuel", 5000, "VARIABLE");
        }
        long zero = row(u, "2019-06-01", "Gas & Fuel", 7000, "VARIABLE");
        for (int i = 0; i < 10; i++) {
            row(u, LocalDate.parse("2019-05-01").plusDays(i).toString(), "Electronics & Software", 1000 + i, "VARIABLE");
        }
        long huge = row(u, "2019-06-01", "Electronics & Software", 1_000_000_000_000L, "VARIABLE");
        event(u, classified("MANUAL_CREATED", List.of(negative, insufficient, zero, huge), List.of()));
        relay().runOnce();

        assertMatchesFullRecompute(u, List.of(negative, insufficient, zero, huge));
        assertThat(stored(negative).score()).startsWith("-");
        assertThat(stored(negative).reason()).isNull();
        assertThat(stored(insufficient)).isEqualTo(new Judgement(false, "INSUFFICIENT_SAMPLES", null, -1, null, null));
        assertThat(stored(zero)).isEqualTo(new Judgement(false, "ZERO_VARIANCE", null, -1, null, null));
        BigDecimal hugeScore = (BigDecimal) tx(huge).get("anomaly_score");
        assertThat(hugeScore.scale()).isEqualTo(3);
        assertThat(hugeScore.precision() - hugeScore.scale()).isGreaterThan(10);   // NUMERIC(18,3) 안의 큰 점수
        assertThat(analysis(u)).isEqualTo(1);   // 4건이 바뀌어도 이벤트당 1회 (K1)
    }

    @Test
    void anomalyToNormalToAnomalyKeepsTheFirstAlertOnly() {
        long u = user("a4@example.com");
        profile(u, "2019-03-05");
        series(u, "2019-01-01", 10, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 100000, "VARIABLE");
        event(u, classified("MANUAL_CREATED", List.of(t), List.of()));
        relay().runOnce();
        assertThat(tx(t).get("is_anomaly")).isEqualTo(true);
        assertThat(count("SELECT count(*)::int FROM alerts")).isEqualTo(1);

        List<Long> high = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            high.add(row(u, LocalDate.parse("2019-02-01").plusDays(i).toString(), "Restaurants", 100000 + i * 1000L, "VARIABLE"));
        }
        event(u, classified("MANUAL_CREATED", high, List.of(affected("Restaurants", "2019-02-01"))));
        relay().runOnce();
        assertThat(tx(t).get("is_anomaly")).isEqualTo(false);                 // 이상 → 정상
        assertThat(count("SELECT count(*)::int FROM alerts")).isEqualTo(1);   // 기존 알림 보존
        assertMatchesFullRecompute(u, List.of(t));

        jdbcTemplate.update("UPDATE transactions SET expense_type = 'FIXED', billing_day = 1 WHERE id = ANY(?)",
                (Object) high.toArray(Long[]::new));
        event(u, classified("MANUAL_UPDATED", List.of(), List.of(affected("Restaurants", "2019-02-01"))));
        relay().runOnce();
        assertThat(tx(t).get("is_anomaly")).isEqualTo(true);                  // 다시 이상
        assertThat(count("SELECT count(*)::int FROM alerts")).isEqualTo(1);   // 거래당 1건 (uq_alert_anomaly_tx)
        assertThat(tx(t).get("version")).isEqualTo(3L);
        assertThat(analysis(u)).isEqualTo(3);
    }

    @Test
    void alertsOnlyForNewAnomaliesInsideTheSevenDayWindowAndOnlyWithAProfile() {
        long u = user("a5@example.com");
        profile(u, "2019-10-10");
        Map<String, Long> targets = new LinkedHashMap<>();
        String[] cats = {"Restaurants", "Groceries", "Shopping", "Gas & Fuel"};
        String[] days = {"2019-10-04", "2019-10-03", "2019-10-10", "2019-10-11"};   // 시작 경계(기준일 − 6일), 하루 전, 끝 경계, 기준일 뒤
        for (int i = 0; i < cats.length; i++) {
            series(u, "2019-06-01", 12, cats[i]);
            targets.put(days[i], row(u, days[i], cats[i], 90000, "VARIABLE"));
        }
        event(u, classified("MANUAL_CREATED", List.copyOf(targets.values()), List.of()));
        long other = user("a5b@example.com");   // 프로필 없음
        series(other, "2019-06-01", 12, "Restaurants");
        long noProfile = row(other, "2019-10-05", "Restaurants", 90000, "VARIABLE");
        event(other, classified("MANUAL_CREATED", List.of(noProfile), List.of()));
        drain(relay());

        targets.values().forEach(id -> assertThat(tx(id).get("is_anomaly")).isEqualTo(true));
        assertThat(jdbcTemplate.queryForList("SELECT alert_date::text FROM alerts WHERE user_id = ? ORDER BY alert_date",
                String.class, u)).containsExactly("2019-10-04", "2019-10-10");   // 정확히 7개 달력 날짜
        assertThat(tx(noProfile).get("is_anomaly")).isEqualTo(true);
        assertThat(count("SELECT count(*)::int FROM alerts WHERE user_id = ?", other)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested' AND user_id = ?",
                other)).isEqualTo(1);   // 프로필 없음 판단은 5-6
    }

    // ================================================================== 대상·영향 범위·적격

    @Test
    void impactRangeFollowsThePythonWindowIncludingLeapDayAndExcludesSameDayRows() {
        long u = user("b1@example.com");
        series(u, "2018-12-01", 12, "Restaurants");
        long sameDay = row(u, "2019-02-28", "Restaurants", 1200, "VARIABLE");
        long nextDay = row(u, "2019-03-01", "Restaurants", 1200, "VARIABLE");
        long leap = row(u, "2020-02-29", "Restaurants", 1200, "VARIABLE");     // upper(2019-02-28) = 2020-02-29
        long after = row(u, "2020-03-01", "Restaurants", 1200, "VARIABLE");
        long otherCategory = row(u, "2019-05-01", "Groceries", 1200, "VARIABLE");
        long fixed = row(u, "2019-05-01", "Restaurants", 1200, "FIXED");
        event(u, classified("MANUAL_UPDATED", List.of(), List.of(affected("Restaurants", "2019-02-28"))));
        relay().runOnce();
        Set<Long> targets = requestedTargets();
        assertThat(targets).contains(nextDay, leap).doesNotContain(sameDay, after, otherCategory, fixed);
        assertMatchesFullRecompute(u, List.of(nextDay, leap));
    }

    @Test
    void eligibilityUsesIsExcludedAndVariableAndKeepsOverriddenAndPastAnomalies() {
        long u = user("b2@example.com");
        List<Long> normal = series(u, "2019-05-01", 10, "Shopping");
        long pastAnomaly = row(u, "2019-05-20", "Shopping", 90000, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_anomaly = TRUE, anomaly_reason = 'Z_SCORE', anomaly_score = 9.000 "
                + "WHERE id = ?", pastAnomaly);
        long overridden = row(u, "2019-05-21", "Shopping", 1500, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_user_overridden = TRUE, classification_reason = 'USER_OVERRIDE' "
                + "WHERE id = ?", overridden);
        long fixed = row(u, "2019-05-22", "Shopping", 1500, "FIXED");
        long unclassified = row(u, "2019-05-22", "Shopping", 1500, "UNCLASSIFIED");
        long refunded = row(u, "2019-05-23", "Shopping", 1500, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                refunded);
        long income = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, row_fingerprint) VALUES (?, 'CSV', DATE '2019-05-24', 'pay', 'pay', 1500, 'INCOME',
                    'Shopping', md5('i') || md5('j')) RETURNING id""", Long.class, u);
        long card = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, is_excluded, exclusion_reason, row_fingerprint) VALUES (?, 'CSV', DATE '2019-05-24',
                    'card', 'card', 1500, 'EXPENSE', 'Shopping', TRUE, 'CARD_PAYMENT', md5('c') || md5('d')) RETURNING id""",
                Long.class, u);
        long deleted = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, is_excluded, exclusion_reason, deleted_at, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2019-05-24', 'del', 'del', 1500, 'EXPENSE', 'Shopping', 'VARIABLE', TRUE,
                    'MANUAL_DELETED', now(), md5('e') || md5('f')) RETURNING id""", Long.class, u);
        long target = row(u, "2019-06-10", "Shopping", 2000, "VARIABLE");
        event(u, classified("MANUAL_CREATED", List.of(target, overridden, refunded, deleted, income), List.of()));
        relay().runOnce();

        Set<Long> all = requestedAll();
        assertThat(all).containsAll(normal).contains(pastAnomaly, overridden, target)
                .doesNotContain(fixed, unclassified, refunded, income, card, deleted);
        assertThat(requestedTargets()).containsExactlyInAnyOrder(target, overridden);   // 확정 VARIABLE도 판정 대상
        JsonNode result = DETECTOR.requests.getFirst();
        assertThat(result).isNotNull();
        assertMatchesFullRecompute(u, List.of(target, overridden));
        assertThat(tx(overridden).get("expense_type")).isEqualTo("VARIABLE");   // 확정 분류값은 그대로
        assertThat(tx(refunded).get("version")).isEqualTo(0L);                   // 제외 거래는 쓰지 않는다
    }

    @Test
    void csvRowsAreFoundByImportIdAndARefundOriginalOnlyWidensTheImpact() {
        long u = user("b3@example.com");
        long imp = importBatch(u);
        series(u, "2019-03-01", 12, "Restaurants");
        List<Long> imported = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            imported.add(row(u, LocalDate.parse("2019-05-01").plusDays(i).toString(), "Restaurants", 1200 + i, "VARIABLE", imp));
        }
        long importedFixed = row(u, "2019-05-06", "Utilities", 50000, "FIXED", imp);
        long original = row(u, "2019-04-01", "Shopping", 3000, "VARIABLE");
        jdbcTemplate.update("UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED' WHERE id = ?",
                original);
        series(u, "2019-03-01", 10, "Shopping");
        long shoppingLater = row(u, "2019-04-15", "Shopping", 1100, "VARIABLE");
        Map<String, Object> p = classified("CSV_IMPORTED", List.of(original), List.of(affected("Shopping", "2019-04-01")));
        p.put("import_id", imp);
        p.put("inserted_count", 6);
        p.put("coverage_expanded", true);
        p.put("period_start", "2019-05-01");
        p.put("period_end", "2019-05-06");
        event(u, p);
        relay().runOnce();

        assertThat(requestedTargets()).containsAll(imported).contains(shoppingLater).doesNotContain(original, importedFixed);
        assertThat(requestedAll()).doesNotContain(original);
        assertMatchesFullRecompute(u, imported);
        assertMatchesFullRecompute(u, List.of(shoppingLater));
        JsonNode f = forecastPayload();
        assertThat(f.get("import_id").longValue()).isEqualTo(imp);
        assertThat(f.get("coverage_expanded").booleanValue()).isTrue();
        assertThat(f.get("period_start").asString()).isEqualTo("2019-05-01");
        assertThat(f.get("source_trigger").asString()).isEqualTo("CSV_IMPORTED");
    }

    @Test
    void noTargetsSendsNoHttpAndStillRecordsTheForecastWithCoverageInfo() {
        long u = user("b4@example.com");
        long imp = importBatch(u);
        row(u, "2019-05-01", "Utilities", 50000, "FIXED", imp);
        Map<String, Object> p = classified("CSV_IMPORTED", List.of(), List.of());
        p.put("import_id", imp);
        p.put("coverage_expanded", true);
        p.put("period_start", "2019-05-01");
        p.put("period_end", "2019-05-31");
        long e = event(u, p);
        relay().runOnce();
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(status(e)).isEqualTo("PUBLISHED");
        JsonNode f = forecastPayload();
        assertThat(f.get("changed_count").intValue()).isZero();
        assertThat(f.get("coverage_expanded").booleanValue()).isTrue();
        assertThat(f.get("period_end").asString()).isEqualTo("2019-05-31");
        assertThat(analysis(u)).isZero();
    }

    @Test
    void legacyManualDeleteAndUserOverrideEventsAreProcessed() {
        long u = user("b5@example.com");
        series(u, "2019-01-01", 12, "Groceries");
        long later = row(u, "2019-03-01", "Groceries", 1200, "VARIABLE");
        long deletedEvent = event(u, Map.of("trigger", "MANUAL_DELETED", "transaction_ids", List.of(999_999),
                "affected", List.of(affected("Groceries", "2019-01-05"))));
        relay().runOnce();
        assertThat(status(deletedEvent)).isEqualTo("PUBLISHED");
        assertThat(requestedTargets()).contains(later);
        assertThat(forecastPayload().get("source_trigger").asString()).isEqualTo("MANUAL_DELETED");

        DETECTOR.reset();
        long override = event(u, Map.of("trigger", "USER_OVERRIDE", "transaction_ids", List.of(later),
                "affected", List.of(affected("Groceries", "2019-03-01"))));
        relay().runOnce();
        assertThat(status(override)).isEqualTo("PUBLISHED");
        assertThat(requestedTargets()).contains(later);
        String eventId = jdbcTemplate.queryForObject("SELECT event_id::text FROM outbox_events WHERE id = ?", String.class,
                override);
        assertThat(forecastPayload().get("source_event_id").asString()).isEqualTo(eventId);
    }

    // ================================================================== BASELINE_TOO_LARGE·n(t)

    @Test
    void baselineTooLargeIsABusinessResultOthersAreJudgedAndTheRowStaysInLaterBaselines() {
        long u = user("c1@example.com");
        assertThat(bulk(u, "2018-10-01", 300, 5001, "Restaurants")).isEqualTo(5001);   // 2018-10-01 ~ 2019-07-28
        long big = row(u, "2019-08-01", "Restaurants", 4000, "VARIABLE");             // 창 [2018-08-01, 2019-07-31]: 5,001건
        jdbcTemplate.update("UPDATE transactions SET is_anomaly = TRUE, anomaly_reason = 'Z_SCORE', anomaly_score = 3.000 "
                + "WHERE id = ?", big);
        long later = row(u, "2020-07-20", "Restaurants", 4000, "VARIABLE");           // 창 [2019-07-20, 2020-07-19]
        series(u, "2019-05-01", 12, "Groceries");
        long other = row(u, "2019-08-01", "Groceries", 1200, "VARIABLE");
        event(u, classified("MANUAL_UPDATED", List.of(big, later, other), List.of()));
        relay().runOnce();

        assertThat(requestedTargets()).containsExactlyInAnyOrder(later, other);   // big은 보내지 않는다
        assertThat(requestedAll()).contains(big);                                  // 그래도 later의 기준 분포다
        Map<String, Object> b = tx(big);
        assertThat(b.get("is_anomaly")).isEqualTo(false);                          // 기존 이상 판정 해제
        assertThat(b.get("anomaly_reason")).isEqualTo("BASELINE_TOO_LARGE");
        assertThat(b.get("anomaly_score")).isNull();
        assertThat(b.get("version")).isEqualTo(1L);
        assertMatchesFullRecompute(u, List.of(later, other));
        assertThat(analysis(u)).isEqualTo(1);
        assertThat(forecastPayload().get("changed_count").intValue()).isEqualTo(3);

        // 같은 결과로 다시: 쓰지 않는다
        event(u, classified("MANUAL_UPDATED", List.of(big), List.of()));
        relay().runOnce();
        assertThat(tx(big).get("version")).isEqualTo(1L);
    }

    @Test
    void javaSampleSizesEqualAnIndependentSqlCount() {
        long u = user("c2@example.com");
        bulk(u, "2019-01-01", 400, 600, "Restaurants");
        bulk(u, "2019-02-27", 3, 30, "Groceries");   // 윤년 앞뒤
        series(u, "2020-02-27", 5, "Groceries");
        List<Long> targets = new ArrayList<>();
        for (String d : List.of("2019-06-15", "2020-02-29", "2020-02-28", "2020-03-01", "2019-12-31")) {
            targets.add(row(u, d, "Restaurants", 1300, "VARIABLE"));
            targets.add(row(u, d, "Groceries", 1300, "VARIABLE"));
        }
        long e = event(u, classified("MANUAL_CREATED", targets, List.of()));
        Map<String, Object> ev = jdbcTemplate.queryForMap("SELECT event_id, payload::text AS p FROM outbox_events WHERE id = ?", e);
        ClaimedEvent claimed = new ClaimedEvent(e, (UUID) ev.get("event_id"), u, "TRANSACTION", u,
                OutboxEventType.AnomalyCheckRequested, jsonMapper.readTree((String) ev.get("p")), 0, false, UUID.randomUUID(),
                T0, T0.plusSeconds(120), T0);
        TransactionTemplate ro = new TransactionTemplate(transactionManager);
        ro.setReadOnly(true);
        ro.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        AnomalyInput input = ro.execute(s -> handler().prepare(claimed));
        assertThat(input.targets()).extracting(AnomalyInput.Row::id).containsAll(targets);
        for (AnomalyInput.Row t : input.targets()) {
            assertThat(input.sampleSizes().get(t.id())).as("n(t) of %d", t.id()).isEqualTo(sqlBaselineCount(u, t.id()));
        }
    }

    // ================================================================== 실패 정책

    @Test
    void aFailedSplitRequestSavesNothingAndRecordsNoForecast() {
        long u = user("d1@example.com");
        series(u, "2019-01-01", 12, "Restaurants");
        List<Long> ts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ts.add(row(u, LocalDate.parse("2019-03-01").plusDays(i).toString(), "Restaurants", 90000, "VARIABLE"));
        }
        long e = event(u, classified("MANUAL_CREATED", ts, List.of()));
        DETECTOR.failCalls = Set.of(2, 3);   // 두 번째 요청: 첫 시도와 재시도 모두 500
        relay(handler(2, 5000, 200_000)).runOnce();
        assertThat(DETECTOR.calls.get()).isEqualTo(3);
        assertThat(status(e)).isEqualTo("PENDING");
        assertThat(lastError(e)).isEqualTo("SERVER_ERROR:500");
        assertThat(retryCount(e)).isEqualTo(1);
        ts.forEach(id -> assertThat(tx(id).get("version")).isEqualTo(0L));   // 첫 요청 결과도 저장 안 됨
        assertThat(analysis(u)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isZero();
        assertThat(count("SELECT count(*)::int FROM alerts")).isZero();
    }

    @Test
    void sampleSizeMismatchIsAContractViolationAndDead() {
        long u = user("d2@example.com");
        series(u, "2019-01-01", 12, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        long e = event(u, classified("MANUAL_CREATED", List.of(t), List.of()));
        DETECTOR.mutate = r -> {
            ObjectNode first = (ObjectNode) r.get("results").get(0);
            first.put("sample_size", first.get("sample_size").intValue() + 1);
            return r;
        };
        relay().runOnce();
        assertThat(status(e)).isEqualTo("DEAD");
        assertThat(lastError(e)).isEqualTo("CONTRACT_VIOLATION:ANOMALY_SAMPLE_MISMATCH");
        assertThat(retryCount(e)).isEqualTo(1);
        assertThat(tx(t).get("version")).isEqualTo(0L);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isZero();
    }

    @Test
    void corruptPayloadsAndTooSmallTestLimitsAreImmediatelyDeadWithoutHttp() {
        long u = user("d3@example.com");
        long a = event(u, Map.of("trigger", "SOMETHING", "transaction_ids", List.of(), "affected", List.of()));
        long b = event(u, Map.of("trigger", "USER_OVERRIDE", "affected", List.of()));
        relay().runOnce();
        relay().runOnce();
        for (long id : List.of(a, b)) {
            assertThat(status(id)).isEqualTo("DEAD");
            assertThat(lastError(id)).startsWith("PAYLOAD_INVALID:ANOMALY ");
            assertThat(retryCount(id)).isEqualTo(1);
        }
        assertThat(lastError(a)).isEqualTo("PAYLOAD_INVALID:ANOMALY trigger is not supported");

        long v = user("d3b@example.com");
        series(v, "2019-01-01", 12, "Restaurants");
        long t = row(v, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        long c = event(v, classified("MANUAL_CREATED", List.of(t), List.of()));
        relay(handler(200, 5, 200_000)).runOnce();   // 시험용 한도 5 < 창 12: BASELINE_TOO_LARGE가 아니라 이벤트 실패
        assertThat(status(c)).isEqualTo("DEAD");
        assertThat(lastError(c)).isEqualTo("INPUT_TOO_LARGE:ANOMALY_TARGET");
        assertThat(tx(t).get("anomaly_reason")).isNull();
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    // ================================================================== unnest 저장 정합성

    @Test
    void unnestUpdateMustChangeExactlyThePlannedRowsOrRollsBackEverything() {
        long u = user("e1@example.com");
        long other = user("e1b@example.com");
        long a = row(u, "2019-03-01", "Restaurants", 1000, "VARIABLE");
        long b = row(u, "2019-03-02", "Restaurants", 1000, "VARIABLE");
        long foreign = row(other, "2019-03-02", "Restaurants", 1000, "VARIABLE");
        long fixed = row(u, "2019-03-03", "Restaurants", 1000, "FIXED");
        Instant at = T0;
        BigDecimal s = new BigDecimal("1.250");
        List<List<AnomalyWriter.Change>> bad = List.of(
                List.of(new AnomalyWriter.Change(a, 0, false, null, s), new AnomalyWriter.Change(b, 7, false, null, s)),
                List.of(new AnomalyWriter.Change(a, 0, false, null, s), new AnomalyWriter.Change(foreign, 0, false, null, s)),
                List.of(new AnomalyWriter.Change(a, 0, false, null, s), new AnomalyWriter.Change(fixed, 0, false, null, s)),
                List.of(new AnomalyWriter.Change(a, 0, false, null, s), new AnomalyWriter.Change(999_999, 0, false, null, s)));
        for (List<AnomalyWriter.Change> changes : bad) {
            assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
                writer.updateExactly(u, changes, at);
            })).isInstanceOf(IllegalStateException.class);
            assertThat(tx(a).get("version")).isEqualTo(0L);   // 맞는 행도 롤백
            assertThat(tx(a).get("anomaly_score")).isNull();
        }
        assertThatThrownBy(() -> tx.executeWithoutResult(st -> writer.updateExactly(u,
                List.of(new AnomalyWriter.Change(a, 0, false, null, s), new AnomalyWriter.Change(a, 0, false, null, s)), at)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(st -> writer.updateExactly(u,
                List.of(new AnomalyWriter.Change(a, 0, true, null, s)), at))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.updateExactly(u, List.of(), at)).isInstanceOf(IllegalStateException.class);

        tx.executeWithoutResult(st -> writer.updateExactly(u, List.of(new AnomalyWriter.Change(a, 0, true, "Z_SCORE",
                new BigDecimal("2.500")), new AnomalyWriter.Change(b, 0, false, "INSUFFICIENT_SAMPLES", null)), at));
        assertThat(tx(a)).containsEntry("is_anomaly", true).containsEntry("anomaly_reason", "Z_SCORE")
                .containsEntry("version", 1L);
        assertThat(tx(b)).containsEntry("anomaly_reason", "INSUFFICIENT_SAMPLES").containsEntry("version", 1L);
        assertThat(tx(foreign).get("version")).isEqualTo(0L);
    }

    // ================================================================== 버전 충돌·메타데이터

    @Test
    void versionChangesDuringTheCallRescheduleAndInheritRelayMetadata() {
        long u = user("f1@example.com");
        series(u, "2019-01-01", 12, "Restaurants");
        long t = row(u, "2019-03-01", "Restaurants", 90000, "VARIABLE");
        String root = UUID.randomUUID().toString();
        String of = UUID.randomUUID().toString();
        Map<String, Object> p = classified("MANUAL_CREATED", List.of(t), List.of());
        p.put("_relay", Map.of("recovery", Map.of("root_dead_event_id", root, "recovery_of", of, "attempt", 1)));
        long e = event(u, p);
        java.util.concurrent.atomic.AtomicReference<Object> duringSecondCall = new java.util.concurrent.atomic.AtomicReference<>();
        DETECTOR.beforeRespond = n -> {
            if (n == 1) {   // 원장 변경 없이 대상 거래의 version만 바뀜 (예: 다른 판정 저장)
                jdbcTemplate.update("UPDATE transactions SET version = version + 1 WHERE id = ?", t);
            } else if (n == 2) {
                duringSecondCall.set(tx(t).get("anomaly_reason"));   // 첫 결과는 저장되지 않았다
                jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
            }
        };
        drain(relay());
        assertThat(DETECTOR.calls.get()).isEqualTo(3);
        assertThat(duringSecondCall.get()).isNull();
        assertThat(status(e)).isEqualTo("PUBLISHED");
        assertThat(tx(t).get("is_anomaly")).isEqualTo(true);
        assertThat(tx(t).get("version")).isEqualTo(2L);   // 테스트가 올린 1 + 마지막 저장 1
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'")).isEqualTo(3);
        JsonNode rescheduled = jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE event_type = 'AnomalyCheckRequested' ORDER BY id DESC LIMIT 1""",
                String.class));
        assertThat(rescheduled.get("_relay").get("reschedule_count").intValue()).isEqualTo(2);
        assertThat(rescheduled.get("_relay").get("recovery").get("root_dead_event_id").asString()).isEqualTo(root);
        assertThat(rescheduled.get("source_event_id").asString()).isEqualTo(p.get("source_event_id"));   // 업무 페이로드 그대로
        JsonNode f = forecastPayload();
        assertThat(f.get("_relay").get("recovery").get("recovery_of").asString()).isEqualTo(of);
        assertThat(f.get("analyzed_ledger_version").longValue()).isEqualTo(1);   // 바뀐 원장으로 다시 계산
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isEqualTo(1);
    }
}
