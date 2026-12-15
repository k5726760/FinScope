package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.AdvisoryLockKeys;

import tools.jackson.databind.JsonNode;

/**
 * 관리자 점검 모드 API와 공개 서비스 상태 (API §9.4, SPEC §10.7, PX X9 E1·E2·E5·E8).
 */
class ServiceModeAdminApiIntegrationTest extends MaintenanceApiTestSupport {

    private static final String REVOKE = "UPDATE users SET role = 'ROLE_USER', token_version = token_version + 1 WHERE id = ?";

    @Test
    void getReturnsTheStoredRowWithEtagAndOrdinaryUserIs403() {
        Account admin = admin("x9-admin@example.com");
        Account user = user("x9-user@example.com");
        Res r = get(SERVICE_MODE, auth(admin));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("ETag")).isEqualTo("\"0\"");
        JsonNode b = r.json();
        assertThat(b.get("enabled").asBoolean()).isFalse();
        assertThat(b.get("message").isNull()).isTrue();
        assertThat(b.get("expectedEndAt").isNull()).isTrue();
        assertThat(b.get("updatedAt").asString()).endsWith("+09:00");
        assertThat(get(SERVICE_MODE, auth(user)).status()).isEqualTo(403);
        assertThat(putMode(user, "\"0\"", modeBody(true, null, null)).status()).isEqualTo(403);
        assertThat(get(SERVICE_MODE).status()).isEqualTo(401);
        assertThat(modeVersion()).isZero();
        assertThat(auditCount()).isZero();
    }

    @Test
    void stateChangesNoOpsAndAuditActionsFollowTheResultingState() {
        Account admin = admin("x9-admin@example.com");
        Instant end = clock.instant().plusSeconds(3600);
        // OFF → ON
        Res on = putMode(admin, "\"0\"", modeBody(true, "정기 점검 <b>안내</b>", end));
        assertThat(on.status()).as(on.body()).isEqualTo(200);
        assertThat(on.header("ETag")).isEqualTo("\"1\"");
        assertThat(on.json().get("enabled").asBoolean()).isTrue();
        assertThat(on.json().get("message").asString()).isEqualTo("정기 점검 <b>안내</b>");   // 일반 텍스트로 그대로 저장·반환
        // 같은 값: no-op (버전·updated_at·감사 그대로), If-Match는 그대로 확인
        Map<String, Object> before = modeRow();
        Res same = putMode(admin, "\"1\"", modeBody(true, "정기 점검 <b>안내</b>", end.plusMillis(400)));   // 초 미만 버림 → 같은 값
        assertThat(same.status()).isEqualTo(200);
        assertThat(same.header("ETag")).isEqualTo("\"1\"");
        assertThat(modeRow()).isEqualTo(before);
        assertThat(putMode(admin, "\"0\"", modeBody(true, "정기 점검 <b>안내</b>", end)).status()).isEqualTo(409);   // no-op도 버전 확인
        // ON 중 문구만 변경 → SERVICE_MODE_ON
        Res msg = putMode(admin, "\"1\"", modeBody(true, "연장", end));
        assertThat(msg.header("ETag")).isEqualTo("\"2\"");
        // ON 중 종료 예정만 변경 → SERVICE_MODE_ON
        assertThat(putMode(admin, "\"2\"", modeBody(true, "연장", null)).header("ETag")).isEqualTo("\"3\"");
        // ON → OFF (문구 그대로 두고 꺼도 된다)
        Res off = putMode(admin, "\"3\"", modeBody(false, "연장", null));
        assertThat(off.header("ETag")).isEqualTo("\"4\"");
        assertThat(off.json().get("enabled").asBoolean()).isFalse();

        List<Map<String, Object>> audits = audits();
        assertThat(audits.stream().map(a -> a.get("action")).toList())
                .containsExactly("SERVICE_MODE_ON", "SERVICE_MODE_ON", "SERVICE_MODE_ON", "SERVICE_MODE_OFF");
        for (Map<String, Object> a : audits) {
            assertThat(((Number) a.get("actor_user_id")).longValue()).isEqualTo(admin.id());
            assertThat(a.get("target_type")).isEqualTo("SERVICE_MODE");
            assertThat(((Number) a.get("target_id")).longValue()).isEqualTo(1);
            String detail = (String) a.get("detail");
            assertThat(detail).doesNotContain("정기", "점검", "연장", "<b>");   // 문구 원문은 감사에 넣지 않는다
        }
        JsonNode first = JSON.readTree((String) audits.get(0).get("detail"));
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("source", "requestId", "fromEnabled", "toEnabled", "changedFields",
                "version");
        assertThat(first.get("source").asString()).isEqualTo("API");
        assertThat(first.get("fromEnabled").asBoolean()).isFalse();
        assertThat(first.get("toEnabled").asBoolean()).isTrue();
        assertThat(first.get("changedFields").toString()).isEqualTo("[\"enabled\",\"message\",\"expectedEndAt\"]");
        assertThat(JSON.readTree((String) audits.get(1).get("detail")).get("changedFields").toString()).isEqualTo("[\"message\"]");
        assertThat(JSON.readTree((String) audits.get(2).get("detail")).get("changedFields").toString()).isEqualTo("[\"expectedEndAt\"]");
        JsonNode last = JSON.readTree((String) audits.get(3).get("detail"));
        assertThat(last.get("fromEnabled").asBoolean()).isTrue();
        assertThat(last.get("toEnabled").asBoolean()).isFalse();
        assertThat(((Number) modeRow().get("updated_by")).longValue()).isEqualTo(admin.id());
    }

    @Test
    void requestIdInAuditIsOnlyTheServerGeneratedOne() {
        Account admin = admin("x9-admin@example.com");
        Res r = putMode(admin, "\"0\"", modeBody(true, null, null));
        String serverId = r.header("X-Request-Id");
        Res r2 = putJson(SERVICE_MODE, modeBody(false, null, null), auth(admin, "If-Match", "\"1\"", "X-Request-Id", "client-supplied-id-1"));
        assertThat(r2.status()).isEqualTo(200);
        List<Map<String, Object>> audits = audits();
        assertThat(JSON.readTree((String) audits.get(0).get("detail")).get("requestId").asString()).isEqualTo(serverId);
        assertThat((String) audits.get(1).get("detail")).doesNotContain("client-supplied-id-1");
        assertThat(JSON.readTree((String) audits.get(1).get("detail")).has("requestId")).isFalse();
    }

    @Test
    void ifMatchAndInputValidation() {
        Account admin = admin("x9-admin@example.com");
        Res missing = putMode(admin, null, modeBody(true, null, null));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        Res stale = putMode(admin, "\"7\"", modeBody(true, null, null));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        String emoji = new String(Character.toChars(0x1F600));
        for (String body : new String[] {modeBody(null, null, null), modeBody(true, "", null), modeBody(true, "   ", null),
                modeBody(true, "m".repeat(501), null), modeBody(true, emoji.repeat(501), null), modeBody(true, "a\u0000b", null),
                "{\"enabled\":true,\"message\":\"a\\ud800b\"}", "{\"enabled\":true,\"unknown\":1}", "{\"enabled\":\"yes\"}",
                "{\"enabled\":true,\"expectedEndAt\":\"tomorrow\"}", "[]"}) {
            Res r = putMode(admin, "\"0\"", body);
            assertThat(r.status()).as(body).isEqualTo(400);
            assertThat(r.json().get("code").asString()).as(body).isEqualTo("INVALID_REQUEST");
        }
        assertThat(putMode(admin, "\"0\"", modeBody(true, emoji.repeat(500), clock.instant().minusSeconds(60))).status()).isEqualTo(200);
        assertThat(modeVersion()).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(1);
    }

    @Test
    void publicStatusShowsTextOnlyWhenOnAndNoAdminDetails() {
        Account admin = admin("x9-admin@example.com");
        Res off = get(STATUS);
        assertThat(off.status()).isEqualTo(200);
        assertThat(off.json().propertyNames()).containsExactlyInAnyOrder("mode", "message", "expectedEndAt", "checkedAt");
        assertThat(off.json().get("mode").asString()).isEqualTo("OFF");
        assertThat(off.json().get("checkedAt").asString()).endsWith("+09:00");
        Instant end = clock.instant().plusSeconds(1800);
        switchMode(admin, true, "점검 문구", end);
        Res on = get(STATUS);
        assertThat(on.json().get("mode").asString()).isEqualTo("ON");
        assertThat(on.json().get("message").asString()).isEqualTo("점검 문구");
        assertThat(java.time.OffsetDateTime.parse(on.json().get("expectedEndAt").asString()).toInstant()).isEqualTo(end);
        assertThat(on.json().propertyNames()).containsExactlyInAnyOrder("mode", "message", "expectedEndAt", "checkedAt");   // 관리자 식별 정보 없음
        switchMode(admin, false, "남은 문구", end);                       // OFF면 문구·종료 예정을 주지 않는다
        Res offAgain = get(STATUS);
        assertThat(offAgain.json().get("mode").asString()).isEqualTo("OFF");
        assertThat(offAgain.json().get("message").isNull()).isTrue();
        assertThat(offAgain.json().get("expectedEndAt").isNull()).isTrue();
        makeStatusUnknown();
        Res unknown = get(STATUS);
        assertThat(unknown.status()).isEqualTo(200);
        assertThat(unknown.json().get("mode").asString()).isEqualTo("UNKNOWN");
        assertThat(unknown.json().get("message").isNull()).isTrue();
        assertThat(unknown.json().get("expectedEndAt").isNull()).isTrue();
        assertThat(unknown.json().get("checkedAt").isNull()).isTrue();    // 캐시를 비웠으므로 정상 조회 이력 없음
        assertThat(unknown.body()).doesNotContain("Exception", "SQL", "service_mode");
    }

    @Test
    void independentDbChangeIsSeenAfterTheTtlAndOnPersistsAfterTheExpectedEnd() {
        Account user = user("x9-user@example.com");
        assertThat(get("/api/v1/me/alerts", auth(user)).status()).isEqualTo(200);   // OFF 캐시
        // 다른 인스턴스·비상 명령이 바꾼 것과 같다(이 인스턴스 캐시는 비우지 않는다)
        assertThat(jdbcTemplate.update("UPDATE service_mode SET enabled = TRUE, expected_end_at = ?, version = version + 1 WHERE id = 1",
                java.sql.Timestamp.from(clock.instant().plusSeconds(10)))).isOne();
        clock.advance(Duration.ofMillis(2_999));
        assertThat(get("/api/v1/me/alerts", auth(user)).status()).isEqualTo(200);   // TTL 안: 아직 OFF
        clock.advance(Duration.ofMillis(1));
        assertThat(get("/api/v1/me/alerts", auth(user)).status()).isEqualTo(503);   // TTL 지남: 새 값
        clock.advance(Duration.ofMinutes(10));                                     // 종료 예정이 지나도
        Res still = get("/api/v1/me/alerts", auth(user));
        assertThat(still.status()).isEqualTo(503);                                  // 자동 OFF 없음
        assertThat(still.header("Retry-After")).isNull();
        assertThat(get(STATUS).json().get("mode").asString()).isEqualTo("ON");
    }

    @Test
    void concurrentPutsWithTheSameVersionChangeOnce() {
        Account a = admin("x9-admin-a@example.com");
        Account b = admin("x9-admin-b@example.com");
        List<Res> results = concurrently(2, i -> putMode(i == 0 ? a : b, "\"0\"", modeBody(true, "동시 " + i, null)));
        assertThat(results.stream().map(Res::status).sorted().toList()).containsExactly(200, 409);
        assertThat(modeVersion()).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(1);
    }

    /** E1: 변경 요청이 ROLE_CHANGE 공유 잠금을 기다리는 동안 행위자의 권한 회수가 커밋되면 403이고 아무것도 바뀌지 않는다 */
    @Test
    void revokeCommittedWhileWaitingGives403AndNothingChanges() throws Exception {
        Account actor = admin("x9-actor@example.com");
        admin("x9-other@example.com");
        Map<String, Object> before = modeRow();
        Holder roleChange = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE, REVOKE, actor.id());
        try {
            CompletableFuture<Res> request = CompletableFuture.supplyAsync(() -> putMode(actor, "\"0\"", modeBody(true, null, null)));
            awaitAdvisoryWaiters(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock", 1);
            roleChange.release();   // 회수(ROLE_USER + token_version + 1) 커밋
            Res r = request.get(30, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.body()).isEqualTo(403);
            assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
            assertThat(r.json().get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");   // X13 오류 문구 1-3: 잠금 뒤 서비스 재확인
        } finally {
            roleChange.abandon();
        }
        assertThat(role(actor.id())).isEqualTo("ROLE_USER");
        assertThat(modeRow()).isEqualTo(before);
        assertThat(auditCount()).isZero();
        assertThat(get(STATUS).json().get("mode").asString()).isEqualTo("OFF");
    }

    /** E1: 변경 트랜잭션이 공유 잠금을 쥔 동안 역할 변경(배타)은 기다리고, 변경이 커밋된 뒤 진행한다 */
    @Test
    void changeHoldingTheSharedLockCommitsBeforeTheRevokeProceeds() throws Exception {
        Account actor = admin("x9-actor@example.com");
        Account other = admin("x9-other@example.com");
        Holder rowLock = hold("SELECT id FROM service_mode WHERE id = 1 FOR NO KEY UPDATE", null);
        try {
            CompletableFuture<Res> change = CompletableFuture.supplyAsync(() -> putMode(actor, "\"0\"", modeBody(true, null, null)));
            awaitLockWaiters(1);   // 변경 요청이 공유 잠금을 쥐고 행 잠금을 기다린다
            assertThat(advisoryHolders(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock")).isOne();
            CompletableFuture<Res> revoke = CompletableFuture.supplyAsync(() -> putJson("/api/v1/admin/users/" + actor.id() + "/role",
                    json("role", "ROLE_USER"), auth(other)));
            awaitAdvisoryWaiters(AdvisoryLockKeys.ROLE_CHANGE, "ExclusiveLock", 1);
            rowLock.release();
            assertThat(change.get(30, TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(revoke.get(30, TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            rowLock.abandon();
        }
        assertThat(audits().stream().map(a -> a.get("action")).toList()).containsExactly("SERVICE_MODE_ON", "ROLE_REVOKE");
        assertThat(role(actor.id())).isEqualTo("ROLE_USER");
        assertThat(modeVersion()).isEqualTo(1);
    }
}
