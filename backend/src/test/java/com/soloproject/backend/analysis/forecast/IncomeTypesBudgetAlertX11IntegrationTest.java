package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * PX X11 일일 예산 초과 알림 (SPEC §3.F·§10.9): FORECAST 처리기가 새 소득 유형의 환산 월 소득으로 예산을 계산한다.
 * 예산 = ⌊(환산 월 소득 − 고정비 0 − 저축 0) ÷ 31(2019-10)⌋. 기대값은 공식으로 따로 계산한 값이다:
 * DAILY 100,000·월~금(k = 5) → 2,166,666 → 69,892, WEEKLY 100,000 → 433,333 → 13,978, NONE → 0(알림 없음).
 * 테스트 전용 DB + WireMock 가짜 예측기(가짜 fixture만).
 */
class IncomeTypesBudgetAlertX11IntegrationTest extends ForecastTestSupport {

    private void insertProfile(long userId, String cycle, long pay, String anchor, Integer workDays) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount,
                    pay_anchor_date, work_days, target_savings) VALUES (?, 1000000, ?, ?, ?, ?, ?, 0)""", userId,
                LocalDate.parse("2019-10-03"), cycle, pay, anchor == null ? null : LocalDate.parse(anchor), workDays);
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
    void dailyBudgetUsesTheWorkDayConversion() {
        long u = user("x11-daily@example.com");
        insertProfile(u, "DAILY", 100_000, null, 31);   // 월~금
        spend(u, 69_893, 69_892);
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();
        List<Map<String, Object>> alerts = budgetAlerts(u);
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27");
        JsonNode p = jsonMapper.readTree((String) alerts.getFirst().get("p"));
        assertThat(p.get("budget").longValue()).isEqualTo(69_892);
        assertThat(p.get("spent").longValue()).isEqualTo(69_893);
        assertThat(p.get("over").longValue()).isEqualTo(1);
    }

    @Test
    void weeklyBudgetUsesTheFiftyTwoWeekConversion() {
        long u = user("x11-weekly@example.com");
        insertProfile(u, "WEEKLY", 100_000, "2019-09-27", null);
        spend(u, 13_979, 13_978);
        profileEvent(u);
        relay().runOnce();
        List<Map<String, Object>> alerts = budgetAlerts(u);
        assertThat(alerts).extracting(m -> m.get("d")).containsExactly("2019-09-27");
        assertThat(jsonMapper.readTree((String) alerts.getFirst().get("p")).get("budget").longValue()).isEqualTo(13_978);
    }

    @Test
    void noneHasAZeroBudgetAndNoBudgetAlertsButTheForecastIsStillSaved() {
        long u = user("x11-none@example.com");
        insertProfile(u, "NONE", 0, null, null);
        spend(u, 900_000, 1);
        profileEvent(u);
        relay().runOnce();
        assertThat(snapshot(u, "2019-10-01")).isNotNull();   // 지출 예측은 그대로 계산한다
        assertThat(budgetAlerts(u)).isEmpty();
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND status <> 'PUBLISHED'", u)).isZero();
    }
}
