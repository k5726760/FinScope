package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X8, SPEC §10.6, API §9.4, D3~D6, AGENTS §9.5 "공지 (X8)"): 관리자 공지 API 7개.
 * 권한(일반 사용자 403), If-Match(누락 400·불일치 409), no-op(버전·시각·감사 불변), 소프트 삭제와 재삭제 204, 입력 경계(코드 포인트·공백·기간)가
 * 실제 PostgreSQL CHECK와 같은지, 감사 detail에 제목·본문·기간 원문이 없고 requestId는 서버 생성 값만인지 확인한다.
 */
class NoticeAdminApiIntegrationTest extends NoticeApiTestSupport {

    private static final String EMOJI = NoticeInputUnitTest.EMOJI;

    private JsonNode detail(Map<String, Object> audit) {
        return JSON.readTree((String) audit.get("detail"));
    }

    @Test
    void ordinaryUserGets403OnEveryAdminNoticeApiAndNothingChanges() {
        Account admin = admin("x8-admin@example.com");
        Account user = user("x8-user@example.com");
        long id = createId(admin, "공지", false, null, null);
        long auditBefore = auditCount();
        Map<String, Object> before = row(id);
        List<Res> rs = List.of(get(ADMIN_NOTICES, auth(user)), create(user, body("t", "b", false, null, null)),
                get(ADMIN_NOTICES + "/" + id, auth(user)), put(user, id, "\"0\"", body("t", "b", false, null, null)),
                remove(user, id, "\"0\""), publish(user, id, "\"0\""), unpublish(user, id, "\"0\""));
        for (Res r : rs) {
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
        }
        assertThat(row(id)).isEqualTo(before);
        assertThat(noticeCount()).isOne();
        assertThat(auditCount()).isEqualTo(auditBefore);
    }

    /** 실행 시각과 무관하게 초가 0인 시각과 아닌 시각의 응답 형식을 고정한다(2026-12-26 정각 분에 실패한 결함의 재현). */
    @Test
    void responseTimesAlwaysIncludeSecondsAndMatchTheHelper() {
        Account admin = admin("x8-admin@example.com");
        Instant zero = Instant.parse("2030-01-01T00:05:00Z");
        Instant nonZero = Instant.parse("2030-01-02T00:05:07Z");
        JsonNode n = create(admin, body("t", "b", false, zero, nonZero)).json();
        assertThat(n.get("publishStartsAt").asString()).isEqualTo("2030-01-01T09:05:00+09:00").isEqualTo(iso(zero));
        assertThat(n.get("publishEndsAt").asString()).isEqualTo("2030-01-02T09:05:07+09:00").isEqualTo(iso(nonZero));
    }

    @Test
    void createReturns201DraftWithEtagAndAuditWithoutContent() {
        Account admin = admin("x8-admin@example.com");
        Instant start = clock.instant().plus(Duration.ofDays(1));
        Res r = create(admin, body("점검 안내 제목", "본문 원문 비밀아님", true, start, start.plus(Duration.ofDays(2))));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("ETag")).isEqualTo("\"0\"");
        JsonNode n = r.json();
        assertThat(n.get("status").asString()).isEqualTo("DRAFT");
        assertThat(n.get("version").asLong()).isZero();
        assertThat(n.get("pinned").asBoolean()).isTrue();
        assertThat(n.get("publishedAt").isNull()).isTrue();
        assertThat(n.get("createdBy").asLong()).isEqualTo(admin.id());
        assertThat(n.get("updatedBy").asLong()).isEqualTo(admin.id());
        assertThat(n.get("publishStartsAt").asString()).isEqualTo(iso(start));
        long id = n.get("id").asLong();
        assertThat(row(id).get("status")).isEqualTo("DRAFT");

        List<Map<String, Object>> audits = audits();
        assertThat(audits).hasSize(1);
        assertThat(audits.getFirst().get("action")).isEqualTo("NOTICE_CREATE");
        assertThat(audits.getFirst().get("target_type")).isEqualTo("NOTICE");
        assertThat(((Number) audits.getFirst().get("target_id")).longValue()).isEqualTo(id);
        assertThat(((Number) audits.getFirst().get("actor_user_id")).longValue()).isEqualTo(admin.id());
        JsonNode d = detail(audits.getFirst());
        assertThat(d.propertyNames()).containsExactlyInAnyOrder("source", "requestId", "toStatus", "toPinned", "version");
        assertThat(d.get("source").asString()).isEqualTo("API");
        assertThat(d.get("requestId").asString()).isEqualTo(r.header("X-Request-Id"));   // 헤더 없이 보내 서버가 만든 값
        assertThat((String) audits.getFirst().get("detail")).doesNotContain("점검 안내 제목", "본문 원문", start.toString(), iso(start),
                admin.email());

        // 생성은 Idempotency-Key를 받지 않는다: 같은 본문을 다시 보내면 새 공지
        assertThat(create(admin, body("t", "b", false, null, null)).status()).isEqualTo(201);
        assertThat(create(admin, body("t", "b", false, null, null)).status()).isEqualTo(201);
        assertThat(noticeCount()).isEqualTo(3);
    }

    @Test
    void ifMatchIsRequiredAndMustMatchForAllFourChanges() {
        Account admin = admin("x8-admin@example.com");
        long id = createId(admin, "공지", false, null, null);
        Map<String, Object> before = row(id);
        String b = body("새 제목", "b", false, null, null);
        List<Res> missing = List.of(put(admin, id, null, b), remove(admin, id, null), publish(admin, id, null), unpublish(admin, id, null));
        for (Res r : missing) {
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
        List<Res> mismatch = List.of(put(admin, id, "\"5\"", b), remove(admin, id, "\"5\""), publish(admin, id, "\"5\""),
                unpublish(admin, id, "\"5\""));
        for (Res r : mismatch) {
            assertThat(r.status()).isEqualTo(409);
            assertThat(r.json().get("code").asString()).isEqualTo("CONCURRENT_MODIFICATION");
        }
        assertThat(put(admin, id, "abc", b).status()).isEqualTo(400);
        assertThat(row(id)).isEqualTo(before);
        assertThat(auditCount()).isOne();   // 생성 1건만
    }

    @Test
    void noOpRequestsKeepVersionTimesAndAuditButStillCheckIfMatch() {
        Account admin = admin("x8-admin@example.com");
        Instant start = clock.instant().minus(Duration.ofHours(1));
        long draft = createId(admin, "제목", true, start, null);
        // 초안 게시 취소: no-op
        clock.advance(Duration.ofSeconds(5));
        Map<String, Object> d0 = row(draft);
        Res u = unpublish(admin, draft, "\"0\"");
        assertThat(u.status()).isEqualTo(200);
        assertThat(u.header("ETag")).isEqualTo("\"0\"");
        assertThat(u.json().get("status").asString()).isEqualTo("DRAFT");
        assertThat(row(draft)).isEqualTo(d0);
        assertThat(put(admin, draft, "\"0\"", body("제목", "본문 " + "제목", true, start, null)).status()).isEqualTo(200);   // 같은 값

        assertThat(row(draft)).isEqualTo(d0);
        assertThat(auditCount()).isOne();
        assertThat(unpublish(admin, draft, "\"7\"").status()).isEqualTo(409);   // no-op에도 버전 확인
        assertThat(unpublish(admin, draft, null).status()).isEqualTo(400);

        String etag = publishNow(admin, draft);
        Map<String, Object> p0 = row(draft);
        long audits = auditCount();
        clock.advance(Duration.ofSeconds(5));
        Res again = publish(admin, draft, etag);   // 이미 게시: no-op
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.header("ETag")).isEqualTo(etag);
        Res samePut = put(admin, draft, etag, body("제목", "본문 " + "제목", true, start, null));
        assertThat(samePut.status()).isEqualTo(200);
        assertThat(samePut.header("ETag")).isEqualTo(etag);
        assertThat(row(draft)).isEqualTo(p0);   // version·updated_at·published_at·sort_at 모두 그대로
        assertThat(auditCount()).isEqualTo(audits);
    }

    @Test
    void unpublishThenRepublishRefreshesPublishedAtAndSortAt() {
        Account admin = admin("x8-admin@example.com");
        long id = createId(admin, "공지", false, null, null);
        publishNow(admin, id);
        Map<String, Object> first = row(id);
        clock.advance(Duration.ofMinutes(3));
        Res un = unpublish(admin, id, etagOf(id));
        assertThat(un.status()).isEqualTo(200);
        assertThat(un.json().get("status").asString()).isEqualTo("DRAFT");
        assertThat(row(id).get("published_at")).isEqualTo(first.get("published_at"));   // 게시 취소는 게시 시각을 지우지 않는다
        clock.advance(Duration.ofMinutes(3));
        Res re = publish(admin, id, un.header("ETag"));
        assertThat(re.status()).isEqualTo(200);
        Map<String, Object> second = row(id);
        assertThat(((java.sql.Timestamp) second.get("published_at")).toInstant()).isEqualTo(clock.instant());
        assertThat(second.get("sort_at")).isEqualTo(second.get("published_at")).isNotEqualTo(first.get("sort_at"));
        assertThat(((Number) second.get("version")).longValue()).isEqualTo(3);
        assertThat(audits().stream().map(a -> a.get("action")).toList())
                .containsExactly("NOTICE_CREATE", "NOTICE_PUBLISH", "NOTICE_UNPUBLISH", "NOTICE_PUBLISH");
        JsonNode d = detail(audits().get(2));
        assertThat(d.propertyNames()).containsExactlyInAnyOrder("source", "requestId", "fromStatus", "toStatus", "version");
        assertThat(d.get("fromStatus").asString()).isEqualTo("PUBLISHED");
        assertThat(d.get("toStatus").asString()).isEqualTo("DRAFT");
        assertThat(d.get("version").asLong()).isEqualTo(2);
    }

    @Test
    void softDeleteIsIdempotentAndDeletedNoticesAre404Elsewhere() {
        Account admin = admin("x8-admin@example.com");
        long id = createId(admin, "공지", true, null, null);
        String etag = publishNow(admin, id);
        Res del = remove(admin, id, etag);
        assertThat(del.status()).isEqualTo(204);
        Map<String, Object> deleted = row(id);
        assertThat(deleted.get("deleted_at")).isNotNull();
        assertThat(deleted.get("status")).isEqualTo("PUBLISHED");   // 소프트 삭제: 행·상태 유지
        long audits = auditCount();
        JsonNode d = detail(audits().getLast());
        assertThat(audits().getLast().get("action")).isEqualTo("NOTICE_DELETE");
        assertThat(d.propertyNames()).containsExactlyInAnyOrder("source", "requestId", "fromStatus", "version");

        // 재삭제: 같은(이제는 지난) ETag든 현재 ETag든 204, 버전·감사 변화 없음
        assertThat(remove(admin, id, etag).status()).isEqualTo(204);
        assertThat(remove(admin, id, etagOf(id)).status()).isEqualTo(204);
        assertThat(remove(admin, id, "\"99\"").status()).isEqualTo(204);
        assertThat(remove(admin, id, null).status()).isEqualTo(400);   // If-Match 필수는 유지
        assertThat(row(id)).isEqualTo(deleted);
        assertThat(auditCount()).isEqualTo(audits);

        String cur = etagOf(id);
        for (Res r : List.of(get(ADMIN_NOTICES + "/" + id, auth(admin)), put(admin, id, cur, body("t", "b", false, null, null)),
                publish(admin, id, cur), unpublish(admin, id, cur), get("/api/v1/notices/" + id))) {
            assertThat(r.status()).isEqualTo(404);
            assertThat(r.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        }
        assertThat(remove(admin, 999_999, "\"0\"").status()).isEqualTo(404);
        assertThat(get(ADMIN_NOTICES, auth(admin)).json().get("items")).isEmpty();
        assertThat(publishedPinnedCount()).isZero();   // 삭제된 고정은 상한 셈에서 빠진다
        assertThat(row(id)).isEqualTo(deleted);
    }

    @Test
    void lengthBoundariesMatchTheDatabaseCharLength() {
        Account admin = admin("x8-admin@example.com");
        Res ok = create(admin, body(EMOJI.repeat(100), EMOJI.repeat(5000), false, null, null));
        assertThat(ok.status()).isEqualTo(201);
        long id = ok.json().get("id").asLong();
        assertThat(jdbcTemplate.queryForObject("SELECT char_length(title) || ',' || char_length(body) FROM notices WHERE id = ?",
                String.class, id)).isEqualTo("100,5000");
        assertThat(ok.json().get("title").asString()).isEqualTo(EMOJI.repeat(100));
        Res ok2 = create(admin, body("가".repeat(100), "b", false, null, null));
        assertThat(ok2.status()).isEqualTo(201);

        long count = noticeCount();
        for (String[] tb : new String[][] {{EMOJI.repeat(101), "b"}, {"가".repeat(101), "b"}, {"t", "b".repeat(5001)},
                {"t", EMOJI.repeat(5001)}, {"", "b"}, {" ", "b"}, {"t", "\n\t "}, {"a\u0000", "b"}}) {
            Res r = create(admin, body(tb[0], tb[1], false, null, null));
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
        Res missing = create(admin, "{\"pinned\":false}");
        assertThat(missing.status()).isEqualTo(400);
        List<String> missingFields = new ArrayList<>();
        missing.json().get("errors").forEach(e -> missingFields.add(e.get("field").asString()));
        assertThat(missingFields).containsExactlyInAnyOrder("title", "body");
        // PUT도 같은 검증
        assertThat(put(admin, id, "\"0\"", body(EMOJI.repeat(101), "b", false, null, null)).status()).isEqualTo(400);
        assertThat(noticeCount()).isEqualTo(count);
        assertThat(version(id)).isZero();
    }

    @Test
    void periodValidationMatchesTheDatabaseCheck() {
        Account admin = admin("x8-admin@example.com");
        Instant s = clock.instant().plus(Duration.ofDays(1));
        assertThat(create(admin, body("t", "b", false, s, s)).status()).isEqualTo(400);
        assertThat(create(admin, body("t", "b", false, s, s.minusSeconds(1))).status()).isEqualTo(400);
        Res bad = create(admin, body("t", "b", false, s, s));
        assertThat(bad.json().get("errors").get(0).get("field").asString()).isEqualTo("publishEndsAt");
        Res ok = create(admin, body("t", "b", false, s, s.plusSeconds(1)));
        assertThat(ok.status()).isEqualTo(201);
        assertThat(jdbcTemplate.queryForObject("SELECT publish_ends_at - publish_starts_at = interval '1 second' FROM notices WHERE id = ?",
                Boolean.class, ok.json().get("id").asLong())).isTrue();
        assertThat(create(admin, body("t", "b", false, s, null)).status()).isEqualTo(201);
        assertThat(create(admin, body("t", "b", false, null, s)).status()).isEqualTo(201);
        // 초 미만은 버려 저장한다
        Res frac = create(admin, json("title", "t", "body", "b", "publishStartsAt", "2030-01-01T09:00:00.987654+09:00"));
        assertThat(frac.status()).isEqualTo(201);
        assertThat(frac.json().get("publishStartsAt").asString()).isEqualTo("2030-01-01T09:00:00+09:00");
        assertThat(create(admin, json("title", "t", "body", "b", "publishStartsAt", "2030-01-01T09:00:00")).status())
                .isEqualTo(400);   // 오프셋 없는 시각
        assertThat(noticeCount()).isEqualTo(4);
    }

    @Test
    void htmlIsStoredAndReturnedAsPlainText() {
        Account admin = admin("x8-admin@example.com");
        String html = "<script>alert('x')</script><b>굵게</b> &amp; <img src=x onerror=1>";
        long id = createId(admin, html, false, null, null);
        assertThat(put(admin, id, "\"0\"", body(html, html, false, null, null)).status()).isEqualTo(200);
        publishNow(admin, id);
        assertThat(row(id).get("title")).isEqualTo(html);
        assertThat(row(id).get("body")).isEqualTo(html);
        JsonNode pub = get("/api/v1/notices/" + id).json();
        assertThat(pub.get("title").asString()).isEqualTo(html);
        assertThat(pub.get("body").asString()).isEqualTo(html);
    }

    @Test
    void unknownFieldsAreRejectedWithoutChanges() {
        Account admin = admin("x8-admin@example.com");
        Res r = create(admin, "{\"title\":\"t\",\"body\":\"b\",\"status\":\"PUBLISHED\"}");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.json().get("errors").get(0).get("field").asString()).isEqualTo("status");
        assertThat(noticeCount()).isZero();
        long id = createId(admin, "t", false, null, null);
        Res p = put(admin, id, "\"0\"", "{\"title\":\"t2\",\"body\":\"b\",\"version\":9}");
        assertThat(p.status()).isEqualTo(400);
        assertThat(version(id)).isZero();
        assertThat(auditCount()).isOne();
    }

    @Test
    void updateAuditListsOnlyChangedFieldNamesAndPinChange() {
        Account admin = admin("x8-admin@example.com");
        Instant s = clock.instant().plus(Duration.ofDays(3));
        long id = createId(admin, "원래 제목", false, null, null);
        Res r = put(admin, id, "\"0\"", body("바뀐 제목 텍스트", "바뀐 본문 텍스트", true, s, null));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("ETag")).isEqualTo("\"1\"");
        assertThat(r.json().get("title").asString()).isEqualTo("바뀐 제목 텍스트");
        Map<String, Object> audit = audits().getLast();
        assertThat(audit.get("action")).isEqualTo("NOTICE_UPDATE");
        JsonNode d = detail(audit);
        assertThat(d.propertyNames()).containsExactlyInAnyOrder("source", "requestId", "changedFields", "fromPinned", "toPinned", "version");
        List<String> changed = new ArrayList<>();
        d.get("changedFields").forEach(f -> changed.add(f.asString()));
        assertThat(changed).containsExactly("title", "body", "pinned", "publishStartsAt");
        assertThat(d.get("fromPinned").asBoolean()).isFalse();
        assertThat(d.get("toPinned").asBoolean()).isTrue();
        assertThat(d.get("version").asLong()).isEqualTo(1);
        assertThat((String) audit.get("detail")).doesNotContain("원래 제목", "바뀐 제목", "바뀐 본문", s.toString(), iso(s));

        Res body2 = put(admin, id, "\"1\"", body("바뀐 제목 텍스트", "또 바뀐 본문", true, s, null));
        JsonNode d2 = detail(audits().getLast());
        assertThat(body2.status()).isEqualTo(200);
        assertThat(d2.has("fromPinned")).isFalse();   // 고정이 안 바뀌면 고정 전후를 남기지 않는다
        assertThat(d2.get("changedFields").get(0).asString()).isEqualTo("body");
        assertThat(d2.get("changedFields")).hasSize(1);
    }

    @Test
    void auditStoresOnlyServerGeneratedRequestIds() {
        Account admin = admin("x8-admin@example.com");
        String clientId = "client-supplied-request-id-0123456789";
        Res withHeader = postJson(ADMIN_NOTICES, body("t", "b", false, null, null), auth(admin, "X-Request-Id", clientId));
        assertThat(withHeader.status()).isEqualTo(201);
        assertThat(withHeader.header("X-Request-Id")).isEqualTo(clientId);   // HTTP 계약은 그대로
        assertThat(detail(audits().getLast()).has("requestId")).isFalse();
        String uuidLike = "123e4567-e89b-42d3-a456-426614174000";   // UUID 모양이어도 클라이언트 값은 저장하지 않는다
        long id = withHeader.json().get("id").asLong();
        Res pub = postJson(ADMIN_NOTICES + "/" + id + "/publish", "", auth(admin, "If-Match", "\"0\"", "X-Request-Id", uuidLike));
        assertThat(pub.status()).isEqualTo(200);
        assertThat(detail(audits().getLast()).has("requestId")).isFalse();
        Res noHeader = unpublish(admin, id, pub.header("ETag"));
        assertThat(detail(audits().getLast()).get("requestId").asString()).isEqualTo(noHeader.header("X-Request-Id"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE detail::text LIKE ? OR detail::text LIKE ?",
                Long.class, "%" + clientId + "%", "%" + uuidLike + "%")).isZero();
    }

    @Test
    void adminListIncludesDraftsAndOutOfPeriodButNotDeletedOrderedByIdDesc() {
        Account admin = admin("x8-admin@example.com");
        Instant past = clock.instant().minus(Duration.ofDays(2));
        long draft = createId(admin, "초안", false, null, null);
        long expired = createId(admin, "기간 끝", false, past, past.plus(Duration.ofDays(1)));
        publishNow(admin, expired);
        long deleted = createId(admin, "삭제", false, null, null);
        assertThat(remove(admin, deleted, "\"0\"").status()).isEqualTo(204);
        long last = createId(admin, "마지막", true, null, null);

        JsonNode p1 = get(ADMIN_NOTICES + "?limit=2", auth(admin)).json();
        assertThat(p1.get("items").get(0).get("id").asLong()).isEqualTo(last);
        assertThat(p1.get("items").get(1).get("id").asLong()).isEqualTo(expired);
        assertThat(p1.get("items").get(1).get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(p1.get("items").get(0).propertyNames()).containsExactlyInAnyOrder("id", "title", "body", "status", "pinned",
                "publishedAt", "publishStartsAt", "publishEndsAt", "createdBy", "updatedBy", "createdAt", "updatedAt", "version");
        assertThat(p1.get("hasNext").asBoolean()).isTrue();
        JsonNode p2 = get(ADMIN_NOTICES + "?limit=2&cursor=" + p1.get("nextCursor").asString(), auth(admin)).json();
        assertThat(p2.get("items")).hasSize(1);
        assertThat(p2.get("items").get(0).get("id").asLong()).isEqualTo(draft);
        assertThat(p2.get("hasNext").asBoolean()).isFalse();
        assertThat(get(ADMIN_NOTICES + "?cursor=bad", auth(admin)).status()).isEqualTo(400);
        assertThat(get(ADMIN_NOTICES + "?limit=101", auth(admin)).status()).isEqualTo(400);

        Res one = get(ADMIN_NOTICES + "/" + draft, auth(admin));
        assertThat(one.status()).isEqualTo(200);
        assertThat(one.header("ETag")).isEqualTo("\"0\"");
        assertThat(get("/api/v1/notices/" + expired).status()).isEqualTo(404);   // 공개에서는 기간 밖
    }

    @Test
    void editingThePublishStartOfAPublishedNoticeRecomputesSortAt() {
        Account admin = admin("x8-admin@example.com");
        long id = createId(admin, "공지", false, null, null);
        String etag = publishNow(admin, id);
        Instant publishedAt = ((java.sql.Timestamp) row(id).get("published_at")).toInstant();
        Instant later = publishedAt.plus(Duration.ofHours(2));
        Res r = put(admin, id, etag, body("공지", "본문 공지", false, later, null));
        assertThat(r.status()).isEqualTo(200);
        assertThat(((java.sql.Timestamp) row(id).get("sort_at")).toInstant()).isEqualTo(later);
        Res back = put(admin, id, r.header("ETag"), body("공지", "본문 공지", false, null, null));
        assertThat(back.status()).isEqualTo(200);
        assertThat(((java.sql.Timestamp) row(id).get("sort_at")).toInstant()).isEqualTo(publishedAt);
        assertThat(((java.sql.Timestamp) row(id).get("published_at")).toInstant()).isEqualTo(publishedAt);   // 수정은 게시 시각을 바꾸지 않는다
    }
}
