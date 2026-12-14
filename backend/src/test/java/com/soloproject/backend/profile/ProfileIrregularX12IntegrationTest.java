package com.soloproject.backend.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * PX X12 재무 프로필의 비정기 소득 IRREGULAR와 {@code expectedMonthlyIncome} (API §3·§9.5, SCHEMA §12.7, SPEC §10.9 R23) — 실제 HTTP +
 * 테스트 전용 DB. null(입력 안 함)과 0(0원 명시)은 서로 다른 저장값이고, 값이 실제로 바뀔 때만 version·ETag·ForecastRequested가
 * 바뀐다. 잘못된 요청은 업무 데이터를 바꾸지 않는다.
 */
class ProfileIrregularX12IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/financial-profile";
    private static final String OMIT = "omit";
    private String token;
    private long userId;

    @BeforeEach
    void login() {
        token = signupVerifiedAndLogin("x12-owner@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'x12-owner@example.com'", Long.class);
    }

    /** expected가 {@link #OMIT}이면 필드를 보내지 않는다 */
    private static String profile(String cycle, Object pay, Object payday, Object anchor, Object expected) {
        String base = json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-01", "payCycle", cycle, "payAmount", pay,
                "payday", payday, "payAnchorDate", anchor, "targetSavings", 0, "workDays", null);
        if (OMIT.equals(expected)) {
            return base;
        }
        return base.substring(0, base.length() - 1) + ",\"expectedMonthlyIncome\":"
                + (expected instanceof String s ? s : String.valueOf(expected)) + "}";
    }

    private int forecastEvents() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE user_id = ? AND event_type = 'ForecastRequested'",
                Integer.class, userId);
    }

    private Map<String, Object> row() {
        return jdbcTemplate.queryForMap("""
                SELECT pay_cycle, pay_amount, payday, pay_anchor_date, work_days, expected_monthly_income, version, updated_at
                  FROM financial_profiles WHERE user_id = ?""", userId);
    }

    private Res put(String body, String... ifMatch) {
        return ifMatch.length == 0 ? putJson(PATH, body, "Authorization", bearer(token))
                : putJson(PATH, body, "Authorization", bearer(token), "If-Match", ifMatch[0]);
    }

    private static void assertNullField(JsonNode b, String field) {
        assertThat(b.has(field)).as(field).isTrue();
        assertThat(b.get(field).isNull()).as(field).isTrue();
    }

    @Test
    void irregularStoresNoScheduleAndZeroConfirmedIncome() {
        Res res = put(profile("IRREGULAR", 0, null, null, OMIT));
        assertThat(res.status()).as(res.body()).isEqualTo(201);
        JsonNode b = res.json();
        assertThat(b.get("payCycle").asString()).isEqualTo("IRREGULAR");
        assertThat(b.get("monthlyIncome").asLong()).isZero();   // 확정 소득
        assertThat(b.get("payAmount").asLong()).isZero();
        assertNullField(b, "payday");
        assertNullField(b, "payAnchorDate");
        assertNullField(b, "workDays");
        assertNullField(b, "expectedMonthlyIncome");
        assertThat(row()).containsEntry("pay_cycle", "IRREGULAR").containsEntry("payday", null)
                .containsEntry("pay_anchor_date", null).containsEntry("work_days", null)
                .containsEntry("expected_monthly_income", null);
        assertThat(forecastEvents()).isEqualTo(1);
        assertNullField(get(PATH, "Authorization", bearer(token)).json(), "expectedMonthlyIncome");
    }

    /** null → 0 → 0(no-op) → null → 1,500,000 → 같은 값(no-op) → 다른 값 → 최댓값 */
    @Test
    void nullAndZeroAreDifferentValuesAndOnlyRealChangesBumpTheVersion() {
        assertThat(put(profile("IRREGULAR", 0, null, null, null)).status()).isEqualTo(201);

        Res zero = put(profile("IRREGULAR", 0, null, null, 0), "\"0\"");
        assertThat(zero.status()).isEqualTo(200);
        assertThat(zero.header("ETag")).isEqualTo("\"1\"");
        assertThat(zero.json().get("expectedMonthlyIncome").asLong()).isZero();
        assertThat(((Number) row().get("expected_monthly_income")).longValue()).isZero();
        assertThat(forecastEvents()).isEqualTo(2);
        Object updatedAt = row().get("updated_at");

        Res same = put(profile("IRREGULAR", 0, null, null, 0), "\"1\"");
        assertThat(same.status()).isEqualTo(200);
        assertThat(same.header("ETag")).isEqualTo("\"1\"");
        assertThat(forecastEvents()).isEqualTo(2);
        assertThat(row().get("updated_at")).isEqualTo(updatedAt);

        Res back = put(profile("IRREGULAR", 0, null, null, OMIT), "\"1\"");   // 생략 = null (전체 교체)
        assertThat(back.header("ETag")).isEqualTo("\"2\"");
        assertNullField(back.json(), "expectedMonthlyIncome");
        assertThat(row()).containsEntry("expected_monthly_income", null);
        assertThat(forecastEvents()).isEqualTo(3);

        assertThat(put(profile("IRREGULAR", 0, null, null, 1_500_000), "\"2\"").header("ETag")).isEqualTo("\"3\"");
        assertThat(put(profile("IRREGULAR", 0, null, null, 1_500_000), "\"3\"").header("ETag")).isEqualTo("\"3\"");
        assertThat(forecastEvents()).isEqualTo(4);
        Res other = put(profile("IRREGULAR", 0, null, null, 1_600_000), "\"3\"");
        assertThat(other.header("ETag")).isEqualTo("\"4\"");
        assertThat(other.json().get("expectedMonthlyIncome").asLong()).isEqualTo(1_600_000);
        Res max = put(profile("IRREGULAR", 0, null, null, 999_999_999_999L), "\"4\"");
        assertThat(max.status()).isEqualTo(200);
        assertThat(max.json().get("expectedMonthlyIncome").asLong()).isEqualTo(999_999_999_999L);
        assertThat(max.json().get("monthlyIncome").asLong()).isZero();   // 예상 소득은 확정 소득이 아니다
        assertThat(forecastEvents()).isEqualTo(6);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT (payload->>'profile_version')::int FROM outbox_events ORDER BY id DESC LIMIT 1", Integer.class))
                .isEqualTo(5);
    }

    @Test
    void switchingBetweenIrregularAndRegularTypesReplacesTheColumns() {
        assertThat(put(profile("MONTHLY", 3_000_000, 25, null, OMIT)).status()).isEqualTo(201);
        assertNullField(get(PATH, "Authorization", bearer(token)).json(), "expectedMonthlyIncome");
        Res irregular = put(profile("IRREGULAR", 0, null, null, 2_000_000), "\"0\"");
        assertThat(irregular.status()).isEqualTo(200);
        assertThat(row()).containsEntry("pay_cycle", "IRREGULAR").containsEntry("payday", null);
        assertThat(((Number) row().get("expected_monthly_income")).longValue()).isEqualTo(2_000_000);
        Res weekly = put(profile("WEEKLY", 100_000, null, "2019-09-27", null), "\"1\"");
        assertThat(weekly.status()).isEqualTo(200);
        assertThat(weekly.json().get("monthlyIncome").asLong()).isEqualTo(433_333);
        assertThat(row()).containsEntry("expected_monthly_income", null).containsEntry("pay_cycle", "WEEKLY");
        assertThat(forecastEvents()).isEqualTo(3);
    }

    @Test
    void invalidRequestsAreRejectedWithoutAnyChange() {
        assertThat(put(profile("IRREGULAR", 0, null, null, 100)).status()).isEqualTo(201);
        Map<String, Object> before = row();
        record Case(String body, String field, String reason) {
        }
        for (Case c : new Case[] {
                new Case(profile("IRREGULAR", 0, null, null, -1), "expectedMonthlyIncome", "must be greater than or equal to 0"),
                new Case(profile("IRREGULAR", 0, null, null, 1_000_000_000_000L), "expectedMonthlyIncome",
                        "must be less than or equal to 999999999999"),
                new Case(profile("IRREGULAR", 1, null, null, 100), "payAmount", "must be 0 when payCycle is IRREGULAR"),
                new Case(profile("IRREGULAR", 0, 25, null, 100), "payday", "must be null when payCycle is IRREGULAR"),
                new Case(profile("IRREGULAR", 0, null, "2019-09-27", 100), "payAnchorDate",
                        "must be null when payCycle is IRREGULAR"),
                new Case(profile("MONTHLY", 1, 25, null, 0), "expectedMonthlyIncome", "must be null when payCycle is MONTHLY"),
                new Case(profile("NONE", 0, null, null, 0), "expectedMonthlyIncome", "must be null when payCycle is NONE"),
                new Case(profile("YEARLY", 0, null, null, OMIT), "payCycle", "must be MONTHLY or BIWEEKLY")}) {
            Res res = put(c.body(), "\"0\"");
            assertThat(res.status()).as(c.body()).isEqualTo(400);
            JsonNode b = res.json();
            assertThat(b.get("code").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(b.get("errors")).as(c.body()).hasSize(1);
            assertThat(b.get("errors").get(0).get("field").asString()).as(c.body()).isEqualTo(c.field());
            assertThat(b.get("errors").get(0).get("reason").asString()).as(c.body()).isEqualTo(c.reason());
        }
        for (String malformed : new String[] {"1.5", "\"100\"", "true"}) {
            assertThat(put(profile("IRREGULAR", 0, null, null, malformed), "\"0\"").status()).as(malformed).isEqualTo(400);
        }
        assertThat(row()).isEqualTo(before);
        assertThat(forecastEvents()).isEqualTo(1);
    }
}
