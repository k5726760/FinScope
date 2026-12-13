package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X8, SPEC §10.6, API §9.4, AGENTS §9.5 "공지 (X8)"): 공개 목록·상세. 로그인 없이 조회하고, 노출 조건
 * (게시·삭제 아님·시작 포함·종료 제외) 밖이면 404다. 첫 페이지에만 고정 배열, 일반 목록은 고정이 아닌 공지만 (sort_at, id) 내림차순 커서.
 */
class NoticePublicApiIntegrationTest extends NoticeApiTestSupport {

    private List<Long> ids(JsonNode array) {
        List<Long> ids = new ArrayList<>();
        array.forEach(n -> ids.add(n.get("id").asLong()));
        return ids;
    }

    @Test
    void draftDeletedAndUnknownNoticesAre404WithoutLogin() {
        Account admin = admin("x8-admin@example.com");
        long draft = createId(admin, "초안", false, null, null);
        long deleted = createId(admin, "삭제", false, null, null);
        publishNow(admin, deleted);
        assertThat(remove(admin, deleted, etagOf(deleted)).status()).isEqualTo(204);
        long visible = createId(admin, "게시", false, null, null);
        publishNow(admin, visible);

        for (long id : new long[] {draft, deleted, 999_999}) {
            Res r = get("/api/v1/notices/" + id);
            assertThat(r.status()).as("id " + id).isEqualTo(404);
            assertThat(r.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        }
        Res ok = get("/api/v1/notices/" + visible);
        assertThat(ok.status()).isEqualTo(200);
        JsonNode n = ok.json();
        assertThat(n.get("id").asLong()).isEqualTo(visible);
        assertThat(n.get("title").asString()).isEqualTo("게시");
        assertThat(n.propertyNames()).containsExactlyInAnyOrder("id", "title", "body", "pinned", "publishedAt", "publishStartsAt",
                "publishEndsAt", "updatedAt");   // 상태·버전·작성자는 공개 응답에 없다
        assertThat(ids(get("/api/v1/notices").json().get("items"))).containsExactly(visible);
        assertThat(get("/api/v1/notices/abc").status()).isEqualTo(400);
    }

    @Test
    void startIsInclusiveAndEndIsExclusive() {
        Account admin = admin("x8-admin@example.com");
        Instant now = clock.instant();
        Instant start = now.plus(Duration.ofMinutes(10));
        Instant end = now.plus(Duration.ofMinutes(20));
        long id = createId(admin, "기간", false, start, end);
        publishNow(admin, id);

        clock.set(start.minusSeconds(1));
        assertThat(get("/api/v1/notices/" + id).status()).isEqualTo(404);
        assertThat(get("/api/v1/notices").json().get("items")).isEmpty();
        clock.set(start);   // 시작 포함
        assertThat(get("/api/v1/notices/" + id).status()).isEqualTo(200);
        assertThat(ids(get("/api/v1/notices").json().get("items"))).containsExactly(id);
        clock.set(end.minusSeconds(1));
        assertThat(get("/api/v1/notices/" + id).status()).isEqualTo(200);
        clock.set(end.minusNanos(1_000));   // 종료 1마이크로초 전까지 노출
        assertThat(get("/api/v1/notices/" + id).status()).isEqualTo(200);
        clock.set(end);   // 종료 제외
        assertThat(get("/api/v1/notices/" + id).status()).isEqualTo(404);
        assertThat(get("/api/v1/notices").json().get("items")).isEmpty();
    }

    @Test
    void pinnedArrayOnlyOnFirstPageAndNeverDuplicatedInItems() {
        Account admin = admin("x8-admin@example.com");
        List<Long> pinned = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            long id = createId(admin, "고정" + i, true, null, null);
            publishNow(admin, id);
            pinned.add(id);
            clock.advance(Duration.ofSeconds(1));
        }
        List<Long> normal = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long id = createId(admin, "일반" + i, false, null, null);
            publishNow(admin, id);
            normal.add(id);
            clock.advance(Duration.ofSeconds(1));
        }
        long pinnedDraft = createId(admin, "고정 초안", true, null, null);   // 초안 고정은 노출되지 않는다

        JsonNode first = get("/api/v1/notices?limit=2").json();
        assertThat(ids(first.get("pinned"))).containsExactly(pinned.get(2), pinned.get(1), pinned.get(0));   // sort_at 내림차순
        assertThat(ids(first.get("items"))).containsExactly(normal.get(4), normal.get(3));
        assertThat(first.get("hasNext").asBoolean()).isTrue();

        Set<Long> seen = new HashSet<>(ids(first.get("items")));
        List<Long> order = new ArrayList<>(ids(first.get("items")));
        String cursor = first.get("nextCursor").asString();
        while (cursor != null) {
            JsonNode page = get("/api/v1/notices?limit=2&cursor=" + cursor).json();
            assertThat(page.get("pinned")).as("커서 페이지에는 고정 배열이 비어 있다").isEmpty();
            for (long id : ids(page.get("items"))) {
                assertThat(seen.add(id)).as("중복 " + id).isTrue();
                order.add(id);
            }
            cursor = page.get("hasNext").asBoolean() ? page.get("nextCursor").asString() : null;
            if (cursor == null) {
                assertThat(page.get("nextCursor").isNull()).isTrue();
            }
        }
        assertThat(order).containsExactly(normal.get(4), normal.get(3), normal.get(2), normal.get(1), normal.get(0));
        assertThat(order).doesNotContainAnyElementsOf(pinned).doesNotContain(pinnedDraft);
    }

    @Test
    void sameSortAtIsOrderedByIdDescendingAcrossPages() {
        Account admin = admin("x8-admin@example.com");
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 4; i++) {   // 시계를 멈춘 채 게시: published_at·sort_at이 모두 같다
            long id = createId(admin, "동시" + i, false, null, null);
            publishNow(admin, id);
            created.add(id);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(DISTINCT sort_at) FROM notices", Long.class)).isOne();
        JsonNode p1 = get("/api/v1/notices?limit=3").json();
        JsonNode p2 = get("/api/v1/notices?limit=3&cursor=" + p1.get("nextCursor").asString()).json();
        List<Long> all = new ArrayList<>(ids(p1.get("items")));
        all.addAll(ids(p2.get("items")));
        assertThat(all).containsExactly(created.get(3), created.get(2), created.get(1), created.get(0));
        assertThat(p2.get("hasNext").asBoolean()).isFalse();
    }

    @Test
    void sortAtUsesTheLaterOfPublishTimeAndStart() {
        Account admin = admin("x8-admin@example.com");
        Instant now = clock.instant();
        long early = createId(admin, "먼저 게시·나중 시작", false, now.plus(Duration.ofMinutes(30)), null);
        publishNow(admin, early);
        clock.advance(Duration.ofMinutes(1));
        long late = createId(admin, "나중 게시", false, null, null);
        publishNow(admin, late);
        clock.set(now.plus(Duration.ofMinutes(31)));
        assertThat(ids(get("/api/v1/notices").json().get("items"))).containsExactly(early, late);   // sort_at = 시작 시각
        assertThat(jdbcTemplate.queryForObject("SELECT sort_at = publish_starts_at FROM notices WHERE id = ?", Boolean.class, early))
                .isTrue();
    }

    @Test
    void invalidLimitAndCursorAre400() {
        for (String q : new String[] {"limit=0", "limit=101", "limit=x", "cursor=%25%25", "cursor=e30"}) {
            Res r = get("/api/v1/notices?" + q);
            assertThat(r.status()).as(q).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(get("/api/v1/notices?limit=100").status()).isEqualTo(200);
        assertThat(get("/api/v1/notices?limit=1").status()).isEqualTo(200);
        JsonNode empty = get("/api/v1/notices").json();
        assertThat(empty.get("pinned")).isEmpty();
        assertThat(empty.get("items")).isEmpty();
        assertThat(empty.get("nextCursor").isNull()).isTrue();
        assertThat(empty.get("hasNext").asBoolean()).isFalse();
    }

    @Test
    void publicPathsOnlyAllowGetWithoutLogin() {
        assertThat(get("/api/v1/notices").status()).isEqualTo(200);
        assertThat(postJson("/api/v1/notices", "{}").status()).isEqualTo(401);
        assertThat(delete("/api/v1/notices/1").status()).isEqualTo(401);
        assertThat(putJson("/api/v1/notices/1", "{}").status()).isEqualTo(401);
        assertThat(get("/api/v1/admin/notices").status()).isEqualTo(401);
        assertThat(get("/api/v1/admin/notices/1").status()).isEqualTo(401);
    }
}
