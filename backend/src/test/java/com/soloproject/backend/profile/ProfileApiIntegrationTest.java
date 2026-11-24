package com.soloproject.backend.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** 재무 프로필 (API §3, SPEC §3.0, AGENTS §9.2) — 실제 HTTP + 테스트 전용 DB */
class ProfileApiIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/financial-profile";
    private String token;
    private long userId;

    @BeforeEach
    void login() {
        token = signupAndLogin("owner@example.com", "Passw0rd!demo");
        userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'owner@example.com'", Long.class);
    }

    private static String biweekly(long balance) {
        return json("currentBalance", balance, "balanceAsOf", "2019-10-01", "payCycle", "BIWEEKLY",
                "payAmount", 2_690_000, "payday", null, "payAnchorDate", "2019-09-27", "targetSavings", 0);
    }

    private int forecastEvents() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE user_id = ? AND event_type = 'ForecastRequested'",
                Integer.class, userId);
    }

    @Test
    void getWithoutProfileReturns404() {
        Res res = get(PATH, "Authorization", bearer(token));
        assertThat(res.status()).isEqualTo(404);
        assertThat(res.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void createReturns201WithEtagComputedFieldsAndForecastEvent() {
        Res res = putJson(PATH, biweekly(5_000_000), "Authorization", bearer(token));

        assertThat(res.status()).isEqualTo(201);
        assertThat(res.header("ETag")).isEqualTo("\"0\"");
        JsonNode body = res.json();
        assertThat(body.get("monthlyIncome").asLong()).isEqualTo(5_828_333);
        assertThat(body.get("staleBalance").asBoolean()).isTrue(); // 2019-10-01은 35일 넘게 지남
        assertThat(body.get("payday").isNull()).isTrue();
        assertThat(body.get("updatedAt").asString()).endsWith("+09:00");
        assertThat(forecastEvents()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT payload->>'trigger' FROM outbox_events", String.class))
                .isEqualTo("PROFILE_CREATED");

        Res got = get(PATH, "Authorization", bearer(token));
        assertThat(got.status()).isEqualTo(200);
        assertThat(got.header("ETag")).isEqualTo("\"0\"");
        assertThat(got.json().get("currentBalance").asLong()).isEqualTo(5_000_000);
    }

    @Test
    void zeroBalanceAndZeroPayAreAllowed() {
        Res res = putJson(PATH, json("currentBalance", 0, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY",
                "payAmount", 0, "payday", 25, "payAnchorDate", null), "Authorization", bearer(token));
        assertThat(res.status()).isEqualTo(201);
        assertThat(res.json().get("monthlyIncome").asLong()).isZero();
        assertThat(res.json().get("targetSavings").asLong()).isZero();
    }

    @Test
    void samePutKeepsVersionEtagAndEventsButRealChangeBumpsThem() {
        putJson(PATH, biweekly(5_000_000), "Authorization", bearer(token));
        Object updatedAt = jdbcTemplate.queryForObject("SELECT updated_at FROM financial_profiles", Object.class);

        Res same = putJson(PATH, biweekly(5_000_000), "Authorization", bearer(token), "If-Match", "\"0\"");
        assertThat(same.status()).isEqualTo(200);
        assertThat(same.header("ETag")).isEqualTo("\"0\"");
        assertThat(forecastEvents()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT updated_at FROM financial_profiles", Object.class))
                .isEqualTo(updatedAt);

        Res changed = putJson(PATH, biweekly(4_000_000), "Authorization", bearer(token), "If-Match", "\"0\"");
        assertThat(changed.status()).isEqualTo(200);
        assertThat(changed.header("ETag")).isEqualTo("\"1\"");
        assertThat(changed.json().get("currentBalance").asLong()).isEqualTo(4_000_000);
        assertThat(forecastEvents()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT (payload->>'profile_version')::int FROM outbox_events ORDER BY id DESC LIMIT 1", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void ifMatchRules() {
        putJson(PATH, biweekly(5_000_000), "Authorization", bearer(token));

        Res missing = putJson(PATH, biweekly(1), "Authorization", bearer(token));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).containsExactly("If-Match");

        Res stale = putJson(PATH, biweekly(1), "Authorization", bearer(token), "If-Match", "\"7\"");
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");

        Res malformed = putJson(PATH, biweekly(1), "Authorization", bearer(token), "If-Match", "abc");
        assertThat(malformed.status()).isEqualTo(400);
    }

    @Test
    void payCycleFieldCombinationAndRangesAreValidated() {
        record Case(String body, String field) {
        }
        List<Case> cases = List.of(
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 1,
                        "payday", null, "payAnchorDate", null), "payday"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 1,
                        "payday", 25, "payAnchorDate", "2019-09-27"), "payAnchorDate"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "BIWEEKLY", "payAmount", 1,
                        "payday", 25, "payAnchorDate", "2019-09-27"), "payday"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "BIWEEKLY", "payAmount", 1,
                        "payday", null, "payAnchorDate", null), "payAnchorDate"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 1,
                        "payday", 29), "payday"),
                new Case(json("currentBalance", -1, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 1,
                        "payday", 1), "currentBalance"),
                new Case(json("currentBalance", 1_000_000_000_000L, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY",
                        "payAmount", 1, "payday", 1), "currentBalance"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2999-01-01", "payCycle", "MONTHLY", "payAmount", 1,
                        "payday", 1), "balanceAsOf"),
                new Case(json("currentBalance", 1, "balanceAsOf", "2019-10-01", "payCycle", "WEEKLY", "payAmount", 1,
                        "payday", 1), "payCycle"));
        for (Case c : cases) {
            Res res = putJson(PATH, c.body(), "Authorization", bearer(token));
            assertThat(res.status()).as(c.body()).isEqualTo(400);
            assertThat(res.json().get("errors").findValuesAsString("field")).as(c.body()).contains(c.field());
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isZero();
        assertThat(forecastEvents()).isZero();
    }

    @Test
    void twoTabsUpdatingSameVersionConcurrentlyOnlyOneSucceeds() {
        putJson(PATH, biweekly(5_000_000), "Authorization", bearer(token));

        List<Res> results = concurrently(2, i ->
                putJson(PATH, biweekly(1_000 + i), "Authorization", bearer(token), "If-Match", "\"0\""));

        assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM financial_profiles", Long.class)).isEqualTo(1);
        assertThat(forecastEvents()).isEqualTo(2);
    }

    @Test
    void concurrentFirstCreatesYieldOneProfile() {
        List<Res> results = concurrently(2, i -> putJson(PATH, biweekly(100 + i), "Authorization", bearer(token)));

        // 두 번째 요청은 INSERT가 0건이면 409, 첫 생성이 이미 커밋된 뒤 도착했으면 If-Match 누락 400 (API §3)
        assertThat(results).extracting(Res::status).containsOnlyOnce(201);
        assertThat(results).extracting(Res::status).filteredOn(s -> s != 201).allMatch(s -> s == 409 || s == 400);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM financial_profiles", Integer.class)).isEqualTo(1);
        assertThat(forecastEvents()).isEqualTo(1);
    }

    @Test
    void profileBelongsOnlyToAuthenticatedUserAndBodyUserIdIsIgnored() {
        String other = signupAndLogin("other@example.com", "Passw0rd!demo");
        long otherId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'other@example.com'", Long.class);

        String body = biweekly(5_000_000).replace("{", "{\"userId\":" + otherId + ",");
        assertThat(putJson(PATH, body, "Authorization", bearer(token)).status()).isEqualTo(201);

        assertThat(jdbcTemplate.queryForObject("SELECT user_id FROM financial_profiles", Long.class)).isEqualTo(userId);
        assertThat(get(PATH, "Authorization", bearer(other)).status()).isEqualTo(404);
        assertThat(get(PATH).status()).isEqualTo(401);
    }
}
