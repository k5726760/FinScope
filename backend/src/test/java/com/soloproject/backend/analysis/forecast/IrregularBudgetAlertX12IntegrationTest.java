package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * PX X12 일일 예산 초과 알림의 예산 근거 (SPEC §3.F·§10.9 R23): IRREGULAR이고 예상 월 소득 X가 있으면 X로 예산을 계산하고 payload에
 * {@code budget_basis = EXPECTED_INCOME}을 남긴다. X가 null이면 확정 소득 0(CONFIRMED)이라 예산 0 → 알림 없음. 다른 유형은 CONFIRMED.
 * 예산 = ⌊(X − 고정비 0 − 저축 0) ÷ 31(2019-10)⌋. 기대값은 공식으로 따로 계산한 값이다: X 3,100,000 → 100,000, MONTHLY 3,100,000 → 100,000.
 * 테스트 전용 DB + WireMock 가짜 예측기(가짜 fixture만).
 */
class IrregularBudgetAlertX12IntegrationTest extends ForecastTestSupport {

    private void insertProfile(long userId, String cycle, long pay, Integer payday, Long expected) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    expected_monthly_income, target_savings) VALUES (?, 1000000, ?, ?, ?, ?, ?, 0)""", userId,
                LocalDate.parse("2019-10-03"), cycle, pay, payday, expected);
    }

    private List<Map<String, Object>> budgetAlerts(long userId) {
        return jdbcTemplate.queryForList("""
                SELECT alert_date::text AS d, payload::text AS p FROM alerts
                 WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED' ORDER BY alert_date""", userId);
    }

    private void spend(long u, long overBudgetDay, long equalDay) {
        coverage(u, "2019-07-01", "2019-10-03");
        row(u, "2019-09-27", "Food", overBudgetDay, "VARIABLE", false);
        row(u, "2019-09-28", "Food", equalDay, "VARIABLE", false);   // 예산과 같으면 만들지 않는다
    }

    @Test
    void irregularWithExpectedIncomeUsesItAndRecordsTheBasis() {
        long u = user("x12-irr-alert@example.com");
        insertProfile(u, "IRREGULAR", 0, null, 3_100_000L);
        spend(u, 100_001, 100_000);
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
        List<Map<String, Object>> alerts = budgetAlerts(u);
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27");
        JsonNode p = jsonMapper.readTree((String) alerts.getFirst().get("p"));
        assertThat(p.get("budget").longValue()).isEqualTo(100_000);
        assertThat(p.get("spent").longValue()).isEqualTo(100_001);
        assertThat(p.get("over").longValue()).isEqualTo(1);
        assertThat(p.get("budget_basis").asString()).isEqualTo("EXPECTED_INCOME");
    }

    @Test
    void irregularWithoutExpectedIncomeOrWithZeroHasNoBudgetAlerts() {
        long empty = user("x12-irr-null@example.com");
        insertProfile(empty, "IRREGULAR", 0, null, null);
        spend(empty, 900_000, 1);
        long zero = user("x12-irr-zero@example.com");
        insertProfile(zero, "IRREGULAR", 0, null, 0L);
        spend(zero, 900_000, 1);
        profileEvent(empty);
        profileEvent(zero);
        relay().runOnce();
        assertThat(snapshot(empty, "2019-10-01")).isNotNull();   // 지출 예측은 그대로 계산한다
        assertThat(snapshot(zero, "2019-10-01")).isNotNull();
        assertThat(budgetAlerts(empty)).isEmpty();
        assertThat(budgetAlerts(zero)).isEmpty();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status <> 'PUBLISHED'")).isZero();
    }

    @Test
    void regularTypesRecordConfirmedBasis() {
        long u = user("x12-monthly-alert@example.com");
        insertProfile(u, "MONTHLY", 3_100_000, 25, null);
        spend(u, 100_001, 100_000);
        profileEvent(u);
        relay().runOnce();
        List<Map<String, Object>> alerts = budgetAlerts(u);
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27");
        JsonNode p = jsonMapper.readTree((String) alerts.getFirst().get("p"));
        assertThat(p.get("budget").longValue()).isEqualTo(100_000);
        assertThat(p.get("budget_basis").asString()).isEqualTo("CONFIRMED");
    }
}
