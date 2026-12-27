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
 * 점검 안내 (API §9.4, SPEC §10.7, PX X9 E6). 조회용 데이터이며 점검 모드·요청 차단과 무관하다. SCHEDULED·CANCELLED, 취소는 종료 상태.
 */
class MaintenanceWindowApiIntegrationTest extends MaintenanceApiTestSupport {

    private static final String REVOKE = "UPDATE users SET role = 'ROLE_USER', token_version = token_version + 1 WHERE id = ?";

    private long create(Account a, String title, Instant start, Instant end) {
        Res r = postJson(WINDOWS, windowBody(title, "본문 " + title, start, end), auth(a));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private Map<String, Object> row(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM maintenance_windows WHERE id = ?", id);
    }

    /** 실행 시각과 무관하게 초가 0인 시각과 아닌 시각의 응답 형식을 고정한다. */
    @Test
    void responseTimesAlwaysIncludeSecondsAndMatchTheHelper() {
        Account admin = admin("x9-admin@example.com");
        Instant zero = Instant.parse("2030-01-01T00:05:00Z");
        Instant nonZero = Instant.parse("2030-01-02T00:05:07Z");
        JsonNode n = postJson(WINDOWS, windowBody("t", "b", zero, nonZero), auth(admin)).json();
        assertThat(n.get("scheduledStartAt").asString()).isEqualTo("2030-01-01T09:05:00+09:00").isEqualTo(iso(zero));
        assertThat(n.get("scheduledEndAt").asString()).isEqualTo("2030-01-02T09:05:07+09:00").isEqualTo(iso(nonZero));
    }

    @Test
    void createUpdateCancelWithEtagsNoOpsAndAudits() {
        Account admin = admin("x9-admin@example.com");
        Instant start = clock.instant().plusSeconds(3600);
        Res created = postJson(WINDOWS, windowBody("정기 점검", "<script>본문</script>", start, start.plusSeconds(7200)), auth(admin));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.header("ETag")).isEqualTo("\"0\"");
        JsonNode c = created.json();
        long id = c.get("id").asLong();
        assertThat(c.get("status").asString()).isEqualTo("SCHEDULED");
        assertThat(c.get("body").asString()).isEqualTo("<script>본문</script>");   // 일반 텍스트로 그대로(해석하지 않는다)
        assertThat(c.get("createdBy").asLong()).isEqualTo(admin.id());
        assertThat(c.get("version").asLong()).isZero();

        Res detail = get(WINDOWS + "/" + id, auth(admin));
        assertThat(detail.status()).isEqualTo(200);
        assertThat(detail.header("ETag")).isEqualTo("\"0\"");

        // 같은 값 PUT: no-op (초 미만 차이는 버림)
        Map<String, Object> before = row(id);
        Res same = putJson(WINDOWS + "/" + id, windowBody("정기 점검", "<script>본문</script>", start.plusMillis(300), start.plusSeconds(7200)),
                auth(admin, "If-Match", "\"0\""));
        assertThat(same.status()).isEqualTo(200);
        assertThat(same.header("ETag")).isEqualTo("\"0\"");
        assertThat(row(id)).isEqualTo(before);

        Res updated = putJson(WINDOWS + "/" + id, windowBody("연장 점검", "<script>본문</script>", start, start.plusSeconds(9000)),
                auth(admin, "If-Match", "\"0\""));
        assertThat(updated.status()).isEqualTo(200);
        assertThat(updated.header("ETag")).isEqualTo("\"1\"");
        assertThat(updated.json().get("title").asString()).isEqualTo("연장 점검");

        Res cancelled = postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin, "If-Match", "\"1\""));
        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.header("ETag")).isEqualTo("\"2\"");
        assertThat(cancelled.json().get("status").asString()).isEqualTo("CANCELLED");

        // 재취소: 200 no-op (버전·감사 그대로), 버전이 다르면 409
        Map<String, Object> afterCancel = row(id);
        Res again = postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin, "If-Match", "\"2\""));
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.header("ETag")).isEqualTo("\"2\"");
        assertThat(row(id)).isEqualTo(afterCancel);
        assertThat(postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin, "If-Match", "\"1\"")).status()).isEqualTo(409);
        // 취소된 안내의 PUT: 409 (버전이 맞아도), 변경 없음
        Res putCancelled = putJson(WINDOWS + "/" + id, windowBody("되살림", "본문", start, start.plusSeconds(60)), auth(admin, "If-Match", "\"2\""));
        assertThat(putCancelled.status()).isEqualTo(409);
        assertThat(putCancelled.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        assertThat(row(id)).isEqualTo(afterCancel);

        List<Map<String, Object>> audits = audits();
        assertThat(audits.stream().map(a -> a.get("action")).toList())
                .containsExactly("MAINTENANCE_WINDOW_CREATE", "MAINTENANCE_WINDOW_UPDATE", "MAINTENANCE_WINDOW_CANCEL");
        for (Map<String, Object> a : audits) {
            assertThat(a.get("target_type")).isEqualTo("MAINTENANCE_WINDOW");
            assertThat(((Number) a.get("target_id")).longValue()).isEqualTo(id);
            assertThat((String) a.get("detail")).doesNotContain("정기", "연장", "script", "본문");   // 제목·본문 원문 없음
        }
        assertThat(JSON.readTree((String) audits.get(1).get("detail")).get("changedFields").toString())
                .isEqualTo("[\"title\",\"scheduledEndAt\"]");
        // 점검 안내는 점검 모드를 바꾸지 않는다
        assertThat(modeVersion()).isZero();
        assertThat(get(STATUS).json().get("mode").asString()).isEqualTo("OFF");
    }

    @Test
    void ifMatchNotFoundValidationAndPermissions() {
        Account admin = admin("x9-admin@example.com");
        Account user = user("x9-user@example.com");
        Instant start = clock.instant().plusSeconds(60);
        long id = create(admin, "점검", start, start.plusSeconds(60));
        assertThat(putJson(WINDOWS + "/" + id, windowBody("t", "b", start, start.plusSeconds(1)), auth(admin)).status()).isEqualTo(400);
        assertThat(postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin)).status()).isEqualTo(400);
        assertThat(putJson(WINDOWS + "/" + id, windowBody("t", "b", start, start.plusSeconds(1)), auth(admin, "If-Match", "\"5\"")).status())
                .isEqualTo(409);
        assertThat(postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin, "If-Match", "\"5\"")).status()).isEqualTo(409);
        assertThat(get(WINDOWS + "/999999", auth(admin)).status()).isEqualTo(404);
        assertThat(putJson(WINDOWS + "/999999", windowBody("t", "b", start, start.plusSeconds(1)), auth(admin, "If-Match", "\"0\"")).status())
                .isEqualTo(404);
        assertThat(postJson(WINDOWS + "/999999/cancel", "", auth(admin, "If-Match", "\"0\"")).status()).isEqualTo(404);
        assertThat(postJson(WINDOWS + "/999999/cancel", "", auth(admin)).status()).isEqualTo(400);   // If-Match 누락이 먼저
        String emoji = new String(Character.toChars(0x1F600));
        for (String body : new String[] {windowBody("", "b", start, start.plusSeconds(1)), windowBody("t", " ", start, start.plusSeconds(1)),
                windowBody("가".repeat(101), "b", start, start.plusSeconds(1)), windowBody(emoji.repeat(101), "b", start, start.plusSeconds(1)),
                windowBody("t", "b".repeat(2001), start, start.plusSeconds(1)), windowBody("t", "b", start, start),
                windowBody("t", "b", start, start.minusSeconds(1)), windowBody("t", "b", null, start), windowBody("t\u0000", "b", start, start.plusSeconds(1)),
                "{\"title\":\"t\",\"body\":\"b\",\"scheduledStartAt\":\"2026-12-20T02:00:00+09:00\",\"scheduledEndAt\":\"2026-12-20T03:00:00+09:00\","
                        + "\"status\":\"CANCELLED\"}"}) {
            Res r = postJson(WINDOWS, body, auth(admin));
            assertThat(r.status()).as(body).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(create(admin, emoji.repeat(100), start, start.plusSeconds(1))).isPositive();
        assertThat(postJson(WINDOWS, windowBody("t", "b", start, start.plusSeconds(1)), auth(user)).status()).isEqualTo(403);
        assertThat(get(WINDOWS, auth(user)).status()).isEqualTo(403);
        assertThat(postJson(WINDOWS + "/" + id + "/cancel", "", auth(user, "If-Match", "\"0\"")).status()).isEqualTo(403);
        assertThat(get(WINDOWS).status()).isEqualTo(401);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows", Long.class)).isEqualTo(2);
    }

    @Test
    void adminListUsesAnIdDescendingCursorIncludingCancelled() {
        Account admin = admin("x9-admin@example.com");
        Instant start = clock.instant().minusSeconds(7200);
        long[] ids = new long[5];
        for (int i = 0; i < 5; i++) {
            ids[i] = create(admin, "점검 " + i, start.plusSeconds(i), start.plusSeconds(3600 + i));   // 일부는 이미 끝났다
        }
        assertThat(postJson(WINDOWS + "/" + ids[3] + "/cancel", "", auth(admin, "If-Match", "\"0\"")).status()).isEqualTo(200);
        Res p1 = get(WINDOWS + "?limit=2", auth(admin));
        assertThat(p1.json().get("hasNext").asBoolean()).isTrue();
        assertThat(p1.json().get("items").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(ids[4], ids[3]);
        Res p2 = get(WINDOWS + "?limit=2&cursor=" + p1.json().get("nextCursor").asString(), auth(admin));
        assertThat(p2.json().get("items").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(ids[2], ids[1]);
        Res p3 = get(WINDOWS + "?limit=2&cursor=" + p2.json().get("nextCursor").asString(), auth(admin));
        assertThat(p3.json().get("items").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(ids[0]);
        assertThat(p3.json().get("hasNext").asBoolean()).isFalse();
        assertThat(p3.json().get("nextCursor").isNull()).isTrue();
        for (String bad : new String[] {"?cursor=abc", "?cursor=eyJrIjpbMF19", "?limit=0", "?limit=101"}) {
            assertThat(get(WINDOWS + bad, auth(admin)).status()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void publicViewSplitsCurrentAndUpcomingAndExcludesCancelledAndEnded() {
        Account admin = admin("x9-admin@example.com");
        Instant now = clock.instant();
        long ended = create(admin, "끝남", now.minusSeconds(7200), now.minusSeconds(3600));
        long endsNow = create(admin, "지금 끝남", now.minusSeconds(60), now);                       // 종료 = 지금: 끝남(제외)
        long current = create(admin, "진행 중", now.minusSeconds(60), now.plusSeconds(60));
        long startsNow = create(admin, "지금 시작", now, now.plusSeconds(60));                      // 시작 = 지금: 진행 중
        long upcoming = create(admin, "예정", now.plusSeconds(3600), now.plusSeconds(7200));
        long cancelled = create(admin, "취소", now.plusSeconds(10), now.plusSeconds(20));
        assertThat(postJson(WINDOWS + "/" + cancelled + "/cancel", "", auth(admin, "If-Match", "\"0\"")).status()).isEqualTo(200);

        Res r = get("/api/v1/maintenance");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("current", "upcoming");
        assertThat(r.json().get("current").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(current, startsNow);
        assertThat(r.json().get("upcoming").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(upcoming);
        JsonNode item = r.json().get("upcoming").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "title", "body", "scheduledStartAt", "scheduledEndAt");
        assertThat(r.body()).doesNotContain("\"끝남\"", "취소", "createdBy", "CANCELLED");
        assertThat(ended).isNotEqualTo(endsNow);
        // 예정 시각이 와도 점검 모드는 자동으로 바뀌지 않는다
        clock.advance(Duration.ofSeconds(3601));
        assertThat(get("/api/v1/maintenance").json().get("current").valueStream().map(n -> n.get("id").asLong()).toList()).containsExactly(upcoming);
        assertThat(get(STATUS).json().get("mode").asString()).isEqualTo("OFF");
        assertThat(modeVersion()).isZero();
    }

    @Test
    void revokeCommittedWhileWaitingGives403ForEveryWindowChange() throws Exception {
        Account actor = admin("x9-actor@example.com");
        admin("x9-other@example.com");
        Instant start = clock.instant().plusSeconds(60);
        long id = create(actor, "점검", start, start.plusSeconds(60));
        Map<String, Object> before = row(id);
        long audits = auditCount();
        String[] kinds = {"create", "put", "cancel"};
        for (int i = 0; i < kinds.length; i++) {
            String kind = kinds[i];
            if (i > 0) {
                assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", actor.id())).isOne();
            }
            Account current = i == 0 ? actor : new Account(actor.id(), actor.email(), loginJwt(actor.email()));
            Holder roleChange = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE, REVOKE, actor.id());
            try {
                CompletableFuture<Res> request = CompletableFuture.supplyAsync(() -> switch (kind) {
                    case "create" -> postJson(WINDOWS, windowBody("새 점검", "본문", start, start.plusSeconds(5)), auth(current));
                    case "put" -> putJson(WINDOWS + "/" + id, windowBody("바꿈", "본문", start, start.plusSeconds(5)), auth(current, "If-Match", "\"0\""));
                    default -> postJson(WINDOWS + "/" + id + "/cancel", "", auth(current, "If-Match", "\"0\""));
                });
                awaitAdvisoryWaiters(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock", 1);
                roleChange.release();
                Res r = request.get(30, TimeUnit.SECONDS);
                assertThat(r.status()).as(kind + " " + r.body()).isEqualTo(403);
                assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
                assertThat(r.json().get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");   // X13 오류 문구 1-3: 잠금 뒤 서비스 재확인
            } finally {
                roleChange.abandon();
            }
            assertThat(row(id)).as(kind).isEqualTo(before);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows", Long.class)).isOne();
            assertThat(auditCount()).as(kind).isEqualTo(audits);
        }
    }

    @Test
    void concurrentCancelAndUpdateWithTheSameVersionChangeOnce() {
        Account a = admin("x9-admin-a@example.com");
        Account b = admin("x9-admin-b@example.com");
        Instant start = clock.instant().plusSeconds(60);
        long id = create(a, "점검", start, start.plusSeconds(60));
        List<Res> results = concurrently(2, i -> i == 0
                ? postJson(WINDOWS + "/" + id + "/cancel", "", auth(a, "If-Match", "\"0\""))
                : putJson(WINDOWS + "/" + id, windowBody("바꿈", "본문", start, start.plusSeconds(5)), auth(b, "If-Match", "\"0\"")));
        assertThat(results.stream().map(Res::status).sorted().toList()).containsExactly(200, 409);
        assertThat(((Number) row(id).get("version")).longValue()).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(2);   // 생성 + 성공한 하나
    }
}
