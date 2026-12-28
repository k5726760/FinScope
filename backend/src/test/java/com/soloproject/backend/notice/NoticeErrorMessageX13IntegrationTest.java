package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * X13 오류 문구 개선 1-2 (2026-12-15 사용자 승인) 통합 테스트: 공개·관리자 공지 상세 조회의 404는 "공지사항을 찾을 수 없습니다."이고
 * 없음·초안·게시 해제·삭제를 구분하지 않는다. 상태·코드·형식, 공개 제한(초안·삭제·게시 해제는 공개 조회 불가)은 그대로다.
 * 적용 제외: 공지 변경 경로(수정·게시·게시 해제·삭제)의 404는 공통 문구를 유지한다.
 */
class NoticeErrorMessageX13IntegrationTest extends NoticeApiTestSupport {

    private static final String NOTICE_MESSAGE = "공지사항을 찾을 수 없습니다.";
    private static final String COMMON_MESSAGE = "요청한 정보를 찾을 수 없습니다.";

    private static void assertNotFound(Res r, String message, String what) {
        assertThat(r.status()).as(what + " " + r.body()).isEqualTo(404);
        assertThat(r.json().get("code").asString()).as(what).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(r.json().get("message").asString()).as(what).isEqualTo(message);
        assertThat(r.json().propertyNames()).as(what).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    @Test
    void publicDetailOfMissingDraftUnpublishedAndDeletedNoticesIs404WithTheNoticeMessage() {
        Account admin = admin("x13n-admin@example.com");
        long draft = createId(admin, "초안", false, null, null);
        long unpublished = createId(admin, "게시 해제", false, null, null);
        String etag = publishNow(admin, unpublished);
        assertThat(unpublish(admin, unpublished, etag).status()).isEqualTo(200);
        long deleted = createId(admin, "삭제", false, null, null);
        publishNow(admin, deleted);
        assertThat(remove(admin, deleted, etagOf(deleted)).status()).isEqualTo(204);
        long visible = createId(admin, "게시", false, null, null);
        publishNow(admin, visible);
        List<Map<String, Object>> before = jdbcTemplate.queryForList("SELECT * FROM notices ORDER BY id");
        long audits = auditCount();

        for (long id : new long[] {draft, unpublished, deleted, 999_999}) {
            assertNotFound(get("/api/v1/notices/" + id), NOTICE_MESSAGE, "public " + id);
            assertNotFound(get("/api/v1/notices/" + id, auth(admin)), NOTICE_MESSAGE, "public with admin token " + id);
        }
        assertThat(get("/api/v1/notices/" + visible).status()).isEqualTo(200);   // 공개 공지는 그대로 보인다

        assertThat(jdbcTemplate.queryForList("SELECT * FROM notices ORDER BY id")).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(audits);
    }

    @Test
    void adminDetailOfMissingAndDeletedNoticesIs404WithTheNoticeMessageWhileChangePathsKeepTheCommonMessage() {
        Account admin = admin("x13n-admin2@example.com");
        long draft = createId(admin, "초안", false, null, null);
        long deleted = createId(admin, "삭제", false, null, null);
        assertThat(remove(admin, deleted, etagOf(deleted)).status()).isEqualTo(204);
        List<Map<String, Object>> before = jdbcTemplate.queryForList("SELECT * FROM notices ORDER BY id");
        long audits = auditCount();

        assertThat(get(ADMIN_NOTICES + "/" + draft, auth(admin)).status()).isEqualTo(200);   // 관리자는 초안을 본다
        for (long id : new long[] {deleted, 999_999}) {
            assertNotFound(get(ADMIN_NOTICES + "/" + id, auth(admin)), NOTICE_MESSAGE, "admin detail " + id);
        }

        // 공지 변경 경로의 404는 적용 범위 밖: 공통 문구 유지
        String cur = etagOf(deleted);
        assertNotFound(put(admin, deleted, cur, body("t", "b", false, null, null)), COMMON_MESSAGE, "put deleted");
        assertNotFound(publish(admin, deleted, cur), COMMON_MESSAGE, "publish deleted");
        assertNotFound(unpublish(admin, deleted, cur), COMMON_MESSAGE, "unpublish deleted");
        assertNotFound(remove(admin, 999_999, "\"0\""), COMMON_MESSAGE, "delete missing");

        assertThat(jdbcTemplate.queryForList("SELECT * FROM notices ORDER BY id")).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(audits);
    }
}
