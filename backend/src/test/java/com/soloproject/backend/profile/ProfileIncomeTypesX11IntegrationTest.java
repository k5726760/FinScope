package com.soloproject.backend.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * PX X11 재무 프로필의 소득 유형 WEEKLY·DAILY·NONE과 {@code workDays} (API §3·§9.5, SCHEMA §12.6, U1~U7) — 실제 HTTP + 테스트 전용 DB.
 * 환산 월 소득 기대값은 공식으로 따로 계산한 값이다: WEEKLY 100,000 → 433,333, DAILY 150,000·k = 3 → 1,950,000,
 * DAILY 150,000·k = 2 → 1,300,000, NONE → 0.
 */
class ProfileIncomeTypesX11IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/financial-profile";
    private String token;
    private long userId;

    @BeforeEach
    void login() {
        token = signupVerifiedAndLogin("x11-owner@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'x11-owner@example.com'", Long.class);
    }

    private static String profile(String cycle, long pay, Object payday, Object anchor, Object workDays) {
        return json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-01", "payCycle", cycle, "payAmount", pay,
                "payday", payday, "payAnchorDate", anchor, "targetSavings", 0, "workDays", workDays);
    }

    private int forecastEvents() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE user_id = ? AND event_type = 'ForecastRequested'",
                Integer.class, userId);
    }

    private Map<String, Object> row() {
        return jdbcTemplate.queryForMap("""
                SELECT pay_cycle, pay_amount, payday, pay_anchor_date::text AS anchor, work_days, version, updated_at
                  FROM financial_profiles WHERE user_id = ?""", userId);
    }

    private Res put(String body, String... ifMatch) {
        return ifMatch.length == 0 ? putJson(PATH, body, "Authorization", bearer(token))
                : putJson(PATH, body, "Authorization", bearer(token), "If-Match", ifMatch[0]);
    }

    private static List<String> codes(JsonNode n) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode e : n) {
            out.add(e.asString());
        }
        return out;
    }

    @Test
    void weeklyProfileStoresTheAnchorAndConvertsWithFiftyTwoWeeks() {
        Res res = put(profile("WEEKLY", 100_000, null, "2019-09-27", null));
        assertThat(res.status()).isEqualTo(201);
        JsonNode b = res.json();
        assertThat(b.get("payCycle").asString()).isEqualTo("WEEKLY");
        assertThat(b.get("monthlyIncome").asLong()).isEqualTo(433_333);
        assertThat(b.get("payAnchorDate").asString()).isEqualTo("2019-09-27");
        assertThat(b.get("payday").isNull()).isTrue();
        assertThat(b.has("workDays")).isTrue();
        assertThat(b.get("workDays").isNull()).isTrue();   // 응답에 항상 있고 쓰지 않으면 null
        assertThat(row()).containsEntry("pay_cycle", "WEEKLY").containsEntry("anchor", "2019-09-27")
                .containsEntry("work_days", null).containsEntry("payday", null);
        assertThat(forecastEvents()).isEqualTo(1);
    }

    @Test
    void dailyWorkDaysAreReturnedMondayFirstAndReorderingIsANoOp() {
        Res created = put(profile("DAILY", 150_000, null, null, List.of("FRI", "MON", "WED")));
        assertThat(created.status()).isEqualTo(201);
        assertThat(codes(created.json().get("workDays"))).containsExactly("MON", "WED", "FRI");
        assertThat(created.json().get("monthlyIncome").asLong()).isEqualTo(1_950_000);
        assertThat(((Number) row().get("work_days")).intValue()).isEqualTo(1 + 4 + 16);
        Object updatedAt = row().get("updated_at");

        Res got = get(PATH, "Authorization", bearer(token));
        assertThat(codes(got.json().get("workDays"))).containsExactly("MON", "WED", "FRI");

        Res reordered = put(profile("DAILY", 150_000, null, null, List.of("WED", "FRI", "MON")), "\"0\"");
        assertThat(reordered.status()).isEqualTo(200);
        assertThat(reordered.header("ETag")).isEqualTo("\"0\"");
        assertThat(forecastEvents()).isEqualTo(1);
        assertThat(row().get("updated_at")).isEqualTo(updatedAt);

        Res changed = put(profile("DAILY", 150_000, null, null, List.of("WED", "MON")), "\"0\"");
        assertThat(changed.status()).isEqualTo(200);
        assertThat(changed.header("ETag")).isEqualTo("\"1\"");
        assertThat(codes(changed.json().get("workDays"))).containsExactly("MON", "WED");
        assertThat(changed.json().get("monthlyIncome").asLong()).isEqualTo(1_300_000);
        assertThat(((Number) row().get("work_days")).intValue()).isEqualTo(5);
        assertThat(forecastEvents()).isEqualTo(2);
    }

    @Test
    void noneProfileHasZeroIncomeAndNoScheduleFields() {
        Res res = put(profile("NONE", 0, null, null, null));
        assertThat(res.status()).isEqualTo(201);
        assertThat(res.json().get("monthlyIncome").asLong()).isZero();
        assertThat(res.json().get("payAmount").asLong()).isZero();
        assertThat(row()).containsEntry("pay_cycle", "NONE").containsEntry("payday", null).containsEntry("anchor", null)
                .containsEntry("work_days", null);
    }

    @Test
    void changingTheTypeReplacesTheScheduleColumnsAndRecordsAForecastEachTime() {
        assertThat(put(profile("MONTHLY", 3_000_000, 25, null, null)).status()).isEqualTo(201);
        Res daily = put(profile("DAILY", 100_000, null, null, List.of("SAT", "SUN")), "\"0\"");
        assertThat(daily.status()).isEqualTo(200);
        assertThat(daily.json().get("monthlyIncome").asLong()).isEqualTo(866_666);   // ⌊100,000 × 2 × 52 ÷ 12⌋
        assertThat(row()).containsEntry("payday", null).containsEntry("pay_cycle", "DAILY");
        assertThat(((Number) row().get("work_days")).intValue()).isEqualTo(96);
        Res none = put(profile("NONE", 0, null, null, null), "\"1\"");
        assertThat(none.status()).isEqualTo(200);
        assertThat(row()).containsEntry("work_days", null).containsEntry("pay_cycle", "NONE");
        Res weekly = put(profile("WEEKLY", 1, null, "2019-09-27", null), "\"2\"");
        assertThat(weekly.status()).isEqualTo(200);
        assertThat(weekly.json().get("monthlyIncome").asLong()).isEqualTo(4);
        assertThat(weekly.header("ETag")).isEqualTo("\"3\"");
        assertThat(forecastEvents()).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT (payload->>'profile_version')::int FROM outbox_events ORDER BY id DESC LIMIT 1", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void invalidIncomeTypeRequestsAreRejectedWithoutAnyChange() {
        record Case(String body, String field, String reason, String message) {
        }
        String fmt = "근무 요일의 입력 형식이 올바르지 않습니다.";
        String values = "근무 요일은 MON, TUE, WED, THU, FRI, SAT, SUN 중에서 겹치지 않게 1~7개를 선택해 주세요.";
        String valuesReason = "must be 1 to 7 distinct values of MON, TUE, WED, THU, FRI, SAT, SUN";
        String daily = "\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"DAILY\",\"payAmount\":1";
        List<Case> cases = List.of(
                new Case("{" + daily + "}", "workDays", "must not be null when payCycle is DAILY",
                        "급여 주기가 근무일마다 지급이면 근무 요일을 입력해 주세요."),
                new Case("{" + daily + ",\"workDays\":null}", "workDays", "must not be null when payCycle is DAILY",
                        "급여 주기가 근무일마다 지급이면 근무 요일을 입력해 주세요."),
                new Case("{" + daily + ",\"workDays\":[]}", "workDays", valuesReason, values),
                new Case("{" + daily + ",\"workDays\":[\"MON\",\"MON\"]}", "workDays", valuesReason, values),
                new Case("{" + daily + ",\"workDays\":[\"mon\"]}", "workDays", valuesReason, values),
                new Case("{" + daily + ",\"workDays\":[\"HOLIDAY\"]}", "workDays", valuesReason, values),
                new Case("{" + daily + ",\"workDays\":\"MON\"}", "workDays", "invalid value", fmt),
                new Case("{" + daily + ",\"workDays\":[null]}", "workDays", "invalid value", fmt),
                new Case("{" + daily + ",\"workDays\":[1]}", "workDays", "invalid value", fmt),
                new Case("{" + daily + ",\"workDays\":{\"MON\":true}}", "workDays", "invalid value", fmt),
                new Case(profile("WEEKLY", 1, null, "2019-09-27", List.of("MON")), "workDays",
                        "must be null when payCycle is WEEKLY", "급여 주기가 매주 지급이면 근무 요일을 비워 주세요."),
                new Case(profile("MONTHLY", 1, 25, null, List.of("MON")), "workDays",
                        "must be null when payCycle is MONTHLY", "급여 주기가 매월 지급이면 근무 요일을 비워 주세요."),
                new Case(profile("WEEKLY", 1, null, null, null), "payAnchorDate",
                        "must not be null when payCycle is WEEKLY", "급여 주기가 매주 지급이면 기준 지급일을 입력해 주세요."),
                new Case(profile("NONE", 1, null, null, null), "payAmount", "must be 0 when payCycle is NONE",
                        "급여 주기가 정기 소득 없음이면 회당 급여 금액을 0으로 입력해 주세요."),
                new Case(profile("NONE", 0, 25, null, null), "payday", "must be null when payCycle is NONE",
                        "급여 주기가 정기 소득 없음이면 급여일을 비워 주세요."),
                new Case(profile("YEARLY", 0, null, null, null), "payCycle", "must be MONTHLY or BIWEEKLY",
                        "급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요."));
        for (Case c : cases) {
            Res res = put(c.body());
            assertThat(res.status()).as(c.body()).isEqualTo(400);
            assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
            JsonNode e = res.json().get("errors").get(0);
            assertThat(res.json().get("errors")).as(c.body()).hasSize(1);
            assertThat(e.get("field").asString()).as(c.body()).isEqualTo(c.field());
            assertThat(e.get("reason").asString()).as(c.body()).isEqualTo(c.reason());
            assertThat(e.get("message").asString()).as(c.body()).isEqualTo(c.message());
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isZero();
        assertThat(forecastEvents()).isZero();

        // 저장된 프로필이 있어도 잘못된 요청은 버전·이벤트·값을 바꾸지 않는다
        assertThat(put(profile("DAILY", 1, null, null, List.of("MON"))).status()).isEqualTo(201);
        Map<String, Object> before = row();
        assertThat(put(profile("DAILY", 1, null, null, List.of("MON", "MON")), "\"0\"").status()).isEqualTo(400);
        assertThat(put(profile("NONE", 5, null, null, null), "\"0\"").status()).isEqualTo(400);
        assertThat(row()).isEqualTo(before);
        assertThat(forecastEvents()).isEqualTo(1);
    }

    @Test
    void snakeCaseAliasIsAnUnknownFieldAndOtherUsersCannotSeeTheProfile() {
        Res unknown = putJson(PATH, "{\"currentBalance\":1,\"balanceAsOf\":\"2019-10-01\",\"payCycle\":\"DAILY\","
                + "\"payAmount\":1,\"work_days\":31}", "Authorization", bearer(token));
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("errors").get(0).get("field").asString()).isEqualTo("work_days");

        assertThat(put(profile("DAILY", 1, null, null, List.of("MON"))).status()).isEqualTo(201);
        String other = signupVerifiedAndLogin("x11-other@example.com", "Passw0rd!demo");
        assertThat(get(PATH, "Authorization", bearer(other)).status()).isEqualTo(404);
        assertThat(codes(get(PATH, "Authorization", bearer(token)).json().get("workDays"))).containsExactly("MON");
    }
}
