package com.soloproject.backend.account.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PY Y1, SPEC §11.2, API §2.4·§10.1, AGENTS §9.7): 회원가입 선택 닉네임, {@code GET /api/v1/me}의 nickname·ETag,
 * {@code PATCH /api/v1/me}의 등록·변경·비우기·같은 값·If-Match·입력 오류와 불변 조건(token_version·분석 버전·Outbox·다른 사용자·기존 JWT).
 * 실제 HTTP와 테스트 전용 DB(soloproject_test)만 쓴다. 테스트 데이터는 직접 만든 가짜 값이다.
 */
class NicknameApiY1IntegrationTest extends HttpApiTest {

    private static final String PASSWORD = "Passw0rd!nick";
    private static final String ME = "/api/v1/me";

    @BeforeEach
    void resetLimits() {
        RateLimiterTestAccess.reset(rateLimiter);
    }

    private Res signup(String body) {
        RateLimiterTestAccess.reset(rateLimiter);
        return postJson("/api/v1/auth/signup", body);
    }

    private String login(String email) {
        RateLimiterTestAccess.reset(rateLimiter);
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    private Res me(String jwt) {
        return get(ME, "Authorization", bearer(jwt));
    }

    private Res patch(String jwt, String ifMatch, String body) {
        return ifMatch == null ? patchJson(ME, body, "Authorization", bearer(jwt))
                : patchJson(ME, body, "Authorization", bearer(jwt), "If-Match", ifMatch);
    }

    private Map<String, Object> userRow(String email) {
        return jdbcTemplate.queryForMap("SELECT id, nickname, profile_version, token_version, ledger_version, analysis_version, "
                + "password_hash, role, email_verified_at FROM users WHERE email = ?", email);
    }

    private Map<String, Object> sideEffects() {
        return jdbcTemplate.queryForMap("SELECT (SELECT count(*) FROM outbox_events) AS outbox, (SELECT count(*) FROM admin_audit_logs) "
                + "AS audit, (SELECT count(*) FROM account_tokens) AS tokens, (SELECT count(*) FROM idempotency_keys) AS idem");
    }

    private static JsonNode error(Res r, int status, String code) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.json().get("code").asString()).isEqualTo(code);
        return r.json();
    }

    // ================================================================== 회원가입

    @Test
    void signupWithoutNicknameKeepsTheSameResponseAndStoresNull() {
        Res r = signup(signupJson("y1-plain@example.com", PASSWORD));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt");   // 가입 응답 계약 그대로
        Map<String, Object> row = userRow("y1-plain@example.com");
        assertThat(row.get("nickname")).isNull();
        assertThat(((Number) row.get("profile_version")).longValue()).isZero();
        assertThat(row.get("email_verified_at")).isNull();                  // 이메일 인증 흐름 그대로(미인증으로 시작)
        assertThat(row.get("role")).isEqualTo("ROLE_USER");

        for (String[] c : new String[][] {{"y1-null@example.com", "null"}, {"y1-empty@example.com", "\"\""},
                {"y1-blank@example.com", "\"   \""}}) {
            Res s = signup("{\"email\":\"" + c[0] + "\",\"password\":\"" + PASSWORD + "\",\"nickname\":" + c[1] + "}");
            assertThat(s.status()).as(c[1]).isEqualTo(201);
            assertThat(s.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt");
            assertThat(userRow(c[0]).get("nickname")).as(c[1]).isNull();
        }
    }

    @Test
    void signupWithAValidNicknameStoresTheNormalizedValueAndLeavesProfileVersionZero() {
        Res r = signup("{\"email\":\"y1-nick@example.com\",\"password\":\"" + PASSWORD + "\",\"nickname\":\"  핀플래너  \"}");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt");
        assertThat(r.body()).doesNotContain("핀플래너");
        Map<String, Object> row = userRow("y1-nick@example.com");
        assertThat(row.get("nickname")).isEqualTo("핀플래너");
        assertThat(((Number) row.get("profile_version")).longValue()).isZero();

        String jwt = login("y1-nick@example.com");                         // 로그인 그대로
        Res me = me(jwt);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json().get("nickname").asString()).isEqualTo("핀플래너");
        assertThat(me.header("ETag")).isEqualTo("\"0\"");
        // 다른 사용자가 같은 닉네임으로 가입해도 된다(중복 허용)
        assertThat(signup("{\"email\":\"y1-nick2@example.com\",\"password\":\"" + PASSWORD + "\",\"nickname\":\"핀플래너\"}").status())
                .isEqualTo(201);
    }

    @Test
    void anInvalidNicknameRejectsTheSignupWithoutCreatingAnything() {
        Map<String, Object> before = sideEffects();
        String[][] cases = {
                {"\"a\"", "must be between 2 and 12 characters", "RANGE"},
                {"\"" + "가".repeat(13) + "\"", "must be between 2 and 12 characters", "RANGE"},
                {"\"핀 플래너\"", "must not contain spaces", "FORMAT"},
                {"\"ab!\"", "must contain only Korean, letters, digits, '_' or '-'", "FORMAT"},
                {"\"관리자\"", "is reserved", "UNSUPPORTED_VALUE"},
                {"\"FinScope\"", "is reserved", "UNSUPPORTED_VALUE"},
                {"12", "must be a string", "FORMAT"},
                {"true", "must be a string", "FORMAT"},
                {"[\"ab\"]", "must be a string", "FORMAT"},
                {"{}", "must be a string", "FORMAT"}};
        for (String[] c : cases) {
            Res r = signup("{\"email\":\"y1-bad@example.com\",\"password\":\"" + PASSWORD + "\",\"nickname\":" + c[0] + "}");
            JsonNode body = error(r, 400, "INVALID_REQUEST");
            assertThat(body.get("errors")).as(c[0]).singleElement().satisfies(e -> {
                assertThat(e.get("field").asString()).isEqualTo("nickname");
                assertThat(e.get("reason").asString()).isEqualTo(c[1]);
            });
            assertThat(r.body()).doesNotContain("관리자", "핀 플래너", PASSWORD);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE email = 'y1-bad@example.com'", Long.class)).isZero();
        assertThat(sideEffects()).isEqualTo(before);                        // 사용자·계정 토큰·감사·Outbox 없음
        assertThat(capturedMail.sent()).noneMatch(m -> m.to().equals("y1-bad@example.com"));

        // 닉네임 오류는 다른 필드 오류와 함께 나온다
        Res mixed = signup("{\"email\":\"not-an-email\",\"password\":\"short\",\"nickname\":\"a\"}");
        assertThat(error(mixed, 400, "INVALID_REQUEST").get("errors")).extracting(e -> e.get("field").asString())
                .containsExactlyInAnyOrder("email", "password", "nickname");
        // 엄격 DTO는 그대로: 다른 미지원 필드는 거부
        Res unknown = signup("{\"email\":\"y1-unknown@example.com\",\"password\":\"" + PASSWORD + "\",\"nickname\":\"핀플래너\","
                + "\"profileImage\":\"x\"}");
        assertThat(error(unknown, 400, "INVALID_REQUEST").get("errors")).singleElement()
                .satisfies(e -> assertThat(e.get("field").asString()).isEqualTo("profileImage"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE email = 'y1-unknown@example.com'", Long.class)).isZero();
    }

    // ================================================================== GET /me

    @Test
    void meAlwaysIncludesNicknameAndAnEtagWithTheProfileVersion() {
        String jwt = signupAndLoginReset("y1-me@example.com");
        Res r = me(jwt);
        assertThat(r.status()).isEqualTo(200);
        // PY Y2(2026-12-16, 의도된 계약 변경): 내 정보에 사진 필드 2개(hasProfileImage·profileImageUpdatedAt)가 더해졌다
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt", "role", "emailVerified", "nickname",
                "hasProfileImage", "profileImageUpdatedAt");
        assertThat(r.json().get("nickname").isNull()).isTrue();
        assertThat(r.json().get("role").asString()).isEqualTo("ROLE_USER");
        assertThat(r.json().get("emailVerified").asBoolean()).isFalse();
        assertThat(r.header("ETag")).isEqualTo("\"0\"");
        assertThat(r.header("Access-Control-Expose-Headers")).isNull();      // CORS 없는 요청이라 노출 헤더 없음(ETag는 기존 노출 목록)
        assertThat(r.body()).doesNotContain("profileVersion", "password", "tokenVersion");
        assertThat(get(ME, "Authorization", bearer(jwt), "Origin", TEST_CORS_ORIGIN).header("Access-Control-Expose-Headers"))
                .contains("ETag");
    }

    private String signupAndLoginReset(String email) {
        RateLimiterTestAccess.reset(rateLimiter);
        return signupAndLogin(email, PASSWORD);
    }

    // ================================================================== PATCH /me

    @Test
    void registerChangeClearAndRegisterAgainBumpTheVersionAndKeepEverythingElse() {
        String jwt = signupAndLoginReset("y1-flow@example.com");
        String other = signupAndLoginReset("y1-other@example.com");
        assertThat(patch(other, "\"0\"", "{\"nickname\":\"다른사람\"}").status()).isEqualTo(200);
        Map<String, Object> otherBefore = userRow("y1-other@example.com");
        Map<String, Object> before = userRow("y1-flow@example.com");
        Map<String, Object> effectsBefore = sideEffects();

        Res registered = patch(jwt, "\"0\"", "{\"nickname\":\"  핀플래너 \"}");
        assertThat(registered.status()).as(registered.body()).isEqualTo(200);
        assertThat(registered.json().get("nickname").asString()).isEqualTo("핀플래너");
        assertThat(registered.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt", "role", "emailVerified",
                "nickname", "hasProfileImage", "profileImageUpdatedAt");   // PY Y2 의도된 계약 변경: 사진 필드 2개
        assertThat(registered.header("ETag")).isEqualTo("\"1\"");

        Res changed = patch(jwt, "\"1\"", "{\"nickname\":\"Kim_01\"}");
        assertThat(changed.status()).isEqualTo(200);
        assertThat(changed.json().get("nickname").asString()).isEqualTo("Kim_01");
        assertThat(changed.header("ETag")).isEqualTo("\"2\"");

        Res cleared = patch(jwt, "\"2\"", "{\"nickname\":null}");
        assertThat(cleared.status()).isEqualTo(200);
        assertThat(cleared.json().get("nickname").isNull()).isTrue();
        assertThat(cleared.header("ETag")).isEqualTo("\"3\"");

        Res clearedAgain = patch(jwt, "\"3\"", "{\"nickname\":\"  \"}");      // 빈 값도 비우기, 이미 NULL이라 변경 없음
        assertThat(clearedAgain.status()).isEqualTo(200);
        assertThat(clearedAgain.header("ETag")).isEqualTo("\"3\"");

        Res again = patch(jwt, "\"3\"", "{\"nickname\":\"다시등록\"}");
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json().get("nickname").asString()).isEqualTo("다시등록");
        assertThat(again.header("ETag")).isEqualTo("\"4\"");

        Map<String, Object> after = userRow("y1-flow@example.com");
        assertThat(after.get("nickname")).isEqualTo("다시등록");
        assertThat(((Number) after.get("profile_version")).longValue()).isEqualTo(4L);
        for (String k : List.of("id", "token_version", "ledger_version", "analysis_version", "password_hash", "role", "email_verified_at")) {
            assertThat(after.get(k)).as(k).isEqualTo(before.get(k));        // 인증·분석 버전·비밀번호·역할·인증 상태 그대로
        }
        assertThat(sideEffects()).isEqualTo(effectsBefore);                 // Outbox·감사·계정 토큰·멱등성 키 없음
        assertThat(userRow("y1-other@example.com")).isEqualTo(otherBefore); // 다른 사용자 그대로
        Res me = me(jwt);                                                   // 같은 JWT 계속 유효
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.header("ETag")).isEqualTo("\"4\"");
        assertThat(me.json().get("nickname").asString()).isEqualTo("다시등록");
    }

    @Test
    void theSameValueIsANoOpThatKeepsTheVersion() {
        String jwt = signupAndLoginReset("y1-same@example.com");
        assertThat(patch(jwt, "\"0\"", "{\"nickname\":\"핀플래너\"}").header("ETag")).isEqualTo("\"1\"");
        Res same = patch(jwt, "\"1\"", "{\"nickname\":\" 핀플래너 \"}");     // 정규화 뒤 같은 값
        assertThat(same.status()).isEqualTo(200);
        assertThat(same.header("ETag")).isEqualTo("\"1\"");
        assertThat(same.json().get("nickname").asString()).isEqualTo("핀플래너");
        assertThat(((Number) userRow("y1-same@example.com").get("profile_version")).longValue()).isEqualTo(1L);
        // 처음부터 NULL인 사용자의 null 요청도 변경 없음
        String fresh = signupAndLoginReset("y1-same-null@example.com");
        Res noop = patch(fresh, "\"0\"", "{\"nickname\":null}");
        assertThat(noop.status()).isEqualTo(200);
        assertThat(noop.header("ETag")).isEqualTo("\"0\"");
    }

    @Test
    void ifMatchIsRequiredAndCheckedBeforeTheNoOpDecision() {
        String jwt = signupAndLoginReset("y1-ifmatch@example.com");
        assertThat(patch(jwt, "\"0\"", "{\"nickname\":\"핀플래너\"}").status()).isEqualTo(200);
        Map<String, Object> before = userRow("y1-ifmatch@example.com");

        JsonNode missing = error(patch(jwt, null, "{\"nickname\":\"다른값\"}"), 400, "INVALID_REQUEST");
        assertThat(missing.get("errors")).singleElement().satisfies(e -> {
            assertThat(e.get("field").asString()).isEqualTo("If-Match");
            assertThat(e.get("reason").asString()).isEqualTo("required header is missing");
        });
        for (String bad : new String[] {"\"x\"", "\"-1\"", "*", "\"\"", "\"1, 2\""}) {   // 형식 규칙은 기존 EntityTags 그대로
            JsonNode malformed = error(patch(jwt, bad, "{\"nickname\":\"다른값\"}"), 400, "INVALID_REQUEST");
            assertThat(malformed.get("errors").get(0).get("field").asString()).as(bad).isEqualTo("If-Match");
        }
        // 오래된 버전: 같은 값(no-op이 될 요청)이어도 409
        error(patch(jwt, "\"0\"", "{\"nickname\":\"핀플래너\"}"), 409, "CONCURRENT_MODIFICATION");
        error(patch(jwt, "\"0\"", "{\"nickname\":\"다른값\"}"), 409, "CONCURRENT_MODIFICATION");
        error(patch(jwt, "\"7\"", "{\"nickname\":\"다른값\"}"), 409, "CONCURRENT_MODIFICATION");
        // If-Match 누락은 본문 오류보다 먼저다
        JsonNode both = error(patch(jwt, null, "{}"), 400, "INVALID_REQUEST");
        assertThat(both.get("errors")).singleElement().satisfies(e -> assertThat(e.get("field").asString()).isEqualTo("If-Match"));
        assertThat(userRow("y1-ifmatch@example.com")).isEqualTo(before);
    }

    @Test
    void invalidBodiesAre400AndChangeNothing() {
        String jwt = signupAndLoginReset("y1-body@example.com");
        Map<String, Object> before = userRow("y1-body@example.com");
        String[][] cases = {
                {"{}", "nickname", "must be present"},
                {"{\"nickname\":12}", "nickname", "must be a string"},
                {"{\"nickname\":false}", "nickname", "must be a string"},
                {"{\"nickname\":\"a\"}", "nickname", "must be between 2 and 12 characters"},
                {"{\"nickname\":\"" + "a".repeat(13) + "\"}", "nickname", "must be between 2 and 12 characters"},
                {"{\"nickname\":\"a b\"}", "nickname", "must not contain spaces"},
                {"{\"nickname\":\"ㄱㄴㄷ\"}", "nickname", "must contain only Korean, letters, digits, '_' or '-'"},
                {"{\"nickname\":\"운영자123\"}", "nickname", "is reserved"},
                {"{\"nickname\":\"핀플래너\",\"email\":\"x@example.com\"}", "email", "unknown or not allowed field"},
                {"{\"nickname\":\"핀플래너\",\"role\":\"ROLE_ADMIN\"}", "role", "unknown or not allowed field"},
                {"{\"nickname\":\"핀플래너\",\"profileVersion\":9}", "profileVersion", "unknown or not allowed field"},
                {"[]", "body", "must be a JSON object"}};
        for (String[] c : cases) {
            JsonNode body = error(patch(jwt, "\"0\"", c[0]), 400, "INVALID_REQUEST");
            assertThat(body.get("errors")).as(c[0]).singleElement().satisfies(e -> {
                assertThat(e.get("field").asString()).isEqualTo(c[1]);
                assertThat(e.get("reason").asString()).isEqualTo(c[2]);
            });
        }
        JsonNode missing = error(patch(jwt, "\"0\"", "{}"), 400, "INVALID_REQUEST");
        assertThat(missing.get("errors").get(0).get("message").asString()).isEqualTo("변경할 닉네임 정보를 보내 주세요.");
        assertThat(patch(jwt, "\"0\"", "{\"nickname\":").status()).isEqualTo(400);     // 깨진 JSON
        assertThat(patchJson(ME, "", "Authorization", bearer(jwt), "If-Match", "\"0\"").status()).isEqualTo(400);
        assertThat(userRow("y1-body@example.com")).isEqualTo(before);
    }

    @Test
    void concurrentEditsWithTheSameVersionLetExactlyOneWin() {
        for (int round = 0; round < 5; round++) {
            String email = "y1-race" + round + "@example.com";
            String jwt = signupAndLoginReset(email);
            List<Res> results = concurrently(2, i -> patch(jwt, "\"0\"", "{\"nickname\":\"동시" + i + "\"}"));
            assertThat(results).extracting(Res::status).as("round " + round).containsExactlyInAnyOrder(200, 409);
            Res winner = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow();
            Res loser = results.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
            assertThat(loser.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
            Map<String, Object> row = userRow(email);
            assertThat(row.get("nickname")).isEqualTo(winner.json().get("nickname").asString());
            assertThat(((Number) row.get("profile_version")).longValue()).isEqualTo(1L);
        }
    }

    @Test
    void authenticationIsRequiredAndOnlyTheCallersRowChanges() {
        error(patchJson(ME, "{\"nickname\":\"핀플래너\"}", "If-Match", "\"0\""), 401, "UNAUTHORIZED");
        error(patchJson(ME, "{\"nickname\":\"핀플래너\"}", "Authorization", "Bearer not-a-jwt", "If-Match", "\"0\""), 401, "UNAUTHORIZED");
        String a = signupAndLoginReset("y1-a@example.com");
        signupAndLoginReset("y1-b@example.com");
        Map<String, Object> b = userRow("y1-b@example.com");
        // 본문·쿼리의 다른 사용자 지정은 쓰지 않는다(본문은 미지원 필드로 거부, 쿼리는 무시)
        error(patch(a, "\"0\"", "{\"nickname\":\"핀플래너\",\"userId\":" + b.get("id") + "}"), 400, "INVALID_REQUEST");
        assertThat(patchJson(ME + "?userId=" + b.get("id"), "{\"nickname\":\"핀플래너\"}", "Authorization", bearer(a), "If-Match", "\"0\"")
                .status()).isEqualTo(200);
        assertThat(userRow("y1-a@example.com").get("nickname")).isEqualTo("핀플래너");
        assertThat(userRow("y1-b@example.com")).isEqualTo(b);
    }

    @Test
    void unverifiedUsersCanEditTheirNicknameButFinancialApisStayBlocked() {
        String jwt = signupAndLoginReset("y1-unverified@example.com");
        assertThat(userRow("y1-unverified@example.com").get("email_verified_at")).isNull();
        Res r = patch(jwt, "\"0\"", "{\"nickname\":\"새닉네임\"}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("emailVerified").asBoolean()).isFalse();
        error(get("/api/v1/me/transactions", "Authorization", bearer(jwt)), 403, "EMAIL_NOT_VERIFIED");
        error(get("/api/v1/me/financial-profile", "Authorization", bearer(jwt)), 403, "EMAIL_NOT_VERIFIED");
        // 같은 경로의 다른 메서드는 예외가 아니다
        error(postJson(ME, "{}", "Authorization", bearer(jwt)), 403, "EMAIL_NOT_VERIFIED");
    }

    @Test
    void loginPasswordChangeAndLogoutAllStillWorkAfterANicknameChange() {
        String jwt = signupAndLoginReset("y1-account@example.com");
        assertThat(patch(jwt, "\"0\"", "{\"nickname\":\"핀플래너\"}").status()).isEqualTo(200);
        assertThat(login("y1-account@example.com")).isNotBlank();
        Res change = putJson("/api/v1/me/password", json("currentPassword", PASSWORD, "newPassword", "N3w-Passw0rd!nick"),
                "Authorization", bearer(jwt));
        assertThat(change.status()).isEqualTo(204);
        error(me(jwt), 401, "UNAUTHORIZED");                                 // 비밀번호 변경은 기존처럼 토큰 무효화
        RateLimiterTestAccess.reset(rateLimiter);
        String newJwt = postJson("/api/v1/auth/login", signupJson("y1-account@example.com", "N3w-Passw0rd!nick")).json()
                .get("accessToken").asString();
        assertThat(me(newJwt).json().get("nickname").asString()).isEqualTo("핀플래너");   // 닉네임은 그대로
        assertThat(me(newJwt).header("ETag")).isEqualTo("\"1\"");
        assertThat(postJson("/api/v1/me/logout-all", "", "Authorization", bearer(newJwt)).status()).isEqualTo(204);
        error(me(newJwt), 401, "UNAUTHORIZED");
        assertThat(userRow("y1-account@example.com").get("nickname")).isEqualTo("핀플래너");
    }
}
