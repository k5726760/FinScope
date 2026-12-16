package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 요청 본문 DTO 5종의 알 수 없는 필드 거부 (2026-12-04 P6-7d 개선 F7, 선택지 C) — 실제 HTTP + 테스트 전용 DB.
 * Boot가 만든 JSON 변환기에 엄격한 매퍼가 실제로 등록되는지(배선)와 API별 응답·부작용 없음을 확인한다.
 * 각 API: 정상 요청, 알 수 없는 필드, 값이 null인 알 수 없는 필드, 오타, 필수 누락(기존 Bean Validation 그대로), 섞인 오류.
 */
class StrictRequestBodyIntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!demo";
    private static final String PROFILE_PATH = "/api/v1/me/financial-profile";
    private static final String TX_PATH = "/api/v1/me/transactions";

    private static void assertUnsupported(Res res, String field) {
        assertThat(res.status()).as(field).isEqualTo(400);
        JsonNode b = res.json();
        assertThat(b.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(b.get("message").asString()).isEqualTo("지원하지 않는 입력 항목입니다.");
        assertThat(b.get("traceId").asString()).isEqualTo(res.header("X-Request-Id")).isNotBlank();
        assertThat(b.get("errors")).hasSize(1);
        assertThat(b.get("errors").get(0).get("field").asString()).isEqualTo(field);
        assertThat(b.get("errors").get(0).get("reason").asString()).isEqualTo("unknown or not allowed field");
        assertThat(b.get("errors").get(0).get("message").asString()).isEqualTo("이 요청에서 지원하지 않는 입력 항목입니다.");
    }

    private static String plus(String json, String extra) {
        return json.substring(0, json.length() - 1) + "," + extra + "}";
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long ledgerVersion(String email) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE email = ?", Long.class, email);
    }

    // ------------------------------------------------------------------ 회원가입·로그인

    @Test
    void signupRejectsUnknownFieldsWithoutCreatingAUser() {
        String ok = json("email", "f7-ok@example.com", "password", PASSWORD);
        assertUnsupported(postJson("/api/v1/auth/signup", plus(ok, "\"role\":\"ADMIN\"")), "role");
        // PY Y1 (설계 C7, 의도된 변경): nickname은 이제 지원 필드라 다른 미지원 필드로 엄격 DTO 거부를 확인한다
        assertUnsupported(postJson("/api/v1/auth/signup", plus(ok, "\"displayName\":null")), "displayName");
        assertUnsupported(postJson("/api/v1/auth/signup", plus(ok, "\"profileVersion\":3")), "profileVersion");
        assertUnsupported(postJson("/api/v1/auth/signup",
                json("emial", "f7-ok@example.com", "email", "f7-ok@example.com", "password", PASSWORD)), "emial");
        // 섞인 오류: 알 수 없는 필드 + 비밀번호 정책 위반 → 역직렬화 오류 하나만
        assertUnsupported(postJson("/api/v1/auth/signup", json("email", "f7-ok@example.com", "password", "x", "zzz", 1)), "zzz");
        assertThat(count("users")).isZero();

        // 필수 누락은 기존 Bean Validation 그대로
        Res missing = postJson("/api/v1/auth/signup", json("email", "f7-ok@example.com"));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).contains("password");
        assertThat(count("users")).isZero();

        // 정상 요청
        assertThat(postJson("/api/v1/auth/signup", ok).status()).isEqualTo(201);
        assertThat(count("users")).isEqualTo(1);
    }

    @Test
    void loginRejectsUnknownFieldsAndStillLogsInNormally() {
        signupAndLogin("f7-login@example.com", PASSWORD);
        String ok = json("email", "f7-login@example.com", "password", PASSWORD);
        assertUnsupported(postJson("/api/v1/auth/login", plus(ok, "\"rememberMe\":true")), "rememberMe");
        assertUnsupported(postJson("/api/v1/auth/login", plus(ok, "\"otp\":null")), "otp");
        assertUnsupported(postJson("/api/v1/auth/login", json("email", "f7-login@example.com", "passwrod", PASSWORD)), "passwrod");

        Res missing = postJson("/api/v1/auth/login", json("email", "f7-login@example.com"));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).contains("password");

        Res login = postJson("/api/v1/auth/login", ok);
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.json().get("accessToken").asString()).isNotBlank();
    }

    // ------------------------------------------------------------------ 재무 프로필

    @Test
    void profileRejectsUnknownFieldsWithoutSavingOrRecordingEvents() {
        String token = signupVerifiedAndLogin("f7-profile@example.com", PASSWORD);
        String ok = json("currentBalance", 5_000_000, "balanceAsOf", "2019-10-01", "payCycle", "MONTHLY",
                "payAmount", 3_000_000, "payday", 25);
        assertUnsupported(putJson(PROFILE_PATH, plus(ok, "\"monthlyIncome\":3000000"), "Authorization", bearer(token)),
                "monthlyIncome");
        assertUnsupported(putJson(PROFILE_PATH, plus(ok, "\"extra\":null"), "Authorization", bearer(token)), "extra");
        assertUnsupported(putJson(PROFILE_PATH, plus(ok, "\"targetSaving\":0"), "Authorization", bearer(token)), "targetSaving");
        // 섞인 오류: 오류는 하나만. record DTO는 알려진 필드의 금액 형식 오류를 알 수 없는 필드보다 먼저 보고한다(JSON 순서와 무관)
        Res mixed = putJson(PROFILE_PATH, "{\"zzz\":1," + ok.substring(1).replace("5000000", "1.5"), "Authorization", bearer(token));
        assertThat(mixed.status()).isEqualTo(400);
        assertThat(mixed.json().get("errors")).hasSize(1);
        assertThat(mixed.json().get("errors").get(0).get("field").asString()).isEqualTo("currentBalance");
        assertThat(count("financial_profiles")).isZero();
        assertThat(count("outbox_events")).isZero();

        Res missing = putJson(PROFILE_PATH, json("balanceAsOf", "2019-10-01", "payCycle", "MONTHLY", "payAmount", 1, "payday", 25),
                "Authorization", bearer(token));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).contains("currentBalance");

        // targetSavings 생략·null은 기존대로 허용
        Res created = putJson(PROFILE_PATH, plus(ok, "\"targetSavings\":null"), "Authorization", bearer(token));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.json().get("targetSavings").asLong()).isZero();
    }

    // ------------------------------------------------------------------ 수동 거래 등록·분류 확정

    @Test
    void manualTransactionRejectsUnknownFieldsWithoutSideEffects() {
        String email = "f7-tx@example.com";
        String token = signupVerifiedAndLogin(email, PASSWORD);
        String ok = json("transactedOn", "2019-09-28", "description", "전통시장 현금", "amount", 23_000, "txType", "EXPENSE",
                "category", "Groceries", "accountName", "Cash");
        String key = UUID.randomUUID().toString();
        assertUnsupported(postJson(TX_PATH, plus(ok, "\"source\":\"CSV\""), "Authorization", bearer(token),
                "Idempotency-Key", key), "source");
        assertUnsupported(postJson(TX_PATH, plus(ok, "\"memo\":null"), "Authorization", bearer(token),
                "Idempotency-Key", UUID.randomUUID().toString()), "memo");
        assertUnsupported(postJson(TX_PATH, plus(ok, "\"transactionDate\":\"2019-09-28\""), "Authorization", bearer(token),
                "Idempotency-Key", UUID.randomUUID().toString()), "transactionDate");
        assertThat(count("transactions")).isZero();
        assertThat(count("idempotency_keys")).isZero();   // 실패한 요청은 키를 남기지 않는다
        assertThat(count("outbox_events")).isZero();
        assertThat(ledgerVersion(email)).isZero();

        Res missing = postJson(TX_PATH, json("transactedOn", "2019-09-28", "description", "a", "amount", 1, "txType", "EXPENSE"),
                "Authorization", bearer(token), "Idempotency-Key", UUID.randomUUID().toString());
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("errors").findValuesAsString("field")).contains("category");

        // 실패에 썼던 같은 키로 정상 요청을 보내도 새 요청으로 처리된다
        Res created = postJson(TX_PATH, ok, "Authorization", bearer(token), "Idempotency-Key", key);
        assertThat(created.status()).isEqualTo(201);
        long id = created.json().get("transaction").get("id").asLong();

        String path = TX_PATH + "/" + id + "/expense-type";
        long before = ledgerVersion(email);
        assertUnsupported(patchJson(path, json("expenseType", "FIXED", "applyToSimiliar", true),
                "Authorization", bearer(token), "If-Match", "\"0\""), "applyToSimiliar");
        assertUnsupported(patchJson(path, json("expenseType", "FIXED", "note", null),
                "Authorization", bearer(token), "If-Match", "\"0\""), "note");
        assertThat(ledgerVersion(email)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT is_user_overridden FROM transactions WHERE id = ?", Boolean.class, id))
                .isFalse();

        Res missingType = patchJson(path, json("applyToSimilar", true), "Authorization", bearer(token), "If-Match", "\"0\"");
        assertThat(missingType.status()).isEqualTo(400);
        assertThat(missingType.json().get("errors").findValuesAsString("field")).contains("expenseType");

        Res fixed = patchJson(path, json("expenseType", "FIXED"), "Authorization", bearer(token), "If-Match", "\"0\"");
        assertThat(fixed.status()).isEqualTo(200);
    }
}
