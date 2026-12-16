package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PX X7, API §9.3, SPEC §10.5 S3·S5·D15): 관리자 목록·감사 기록 커서·운영 요약. 관리자만 호출할 수 있고, 응답에는 정해진 필드만
 * 있으며, 다른 사용자의 금융 데이터·비밀번호·토큰이 들어가지 않는다.
 */
class AdminQueryApiIntegrationTest extends AdminApiTestSupport {

    private static final List<String> GETS = List.of("/api/v1/admin/admins", "/api/v1/admin/audit-logs", "/api/v1/admin/ops/summary");

    @Autowired
    private AdminAuditLogRepository audit;

    private Res getAs(Account a, String path) {
        return get(path, "Authorization", bearer(a.jwt()));
    }

    @Test
    void onlyAdminsCanRead() {
        Account normal = user("x7-normal@example.com");
        Account unverified = unverified("x7-unverified@example.com");
        Account admin = admin("x7-admin@example.com");
        for (String path : GETS) {
            Res anonymous = get(path);
            assertThat(anonymous.status()).as(path).isEqualTo(401);
            assertThat(anonymous.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
            for (Account a : new Account[] {normal, unverified}) {
                Res r = getAs(a, path);
                assertThat(r.status()).as(path).isEqualTo(403);
                assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
            }
            assertThat(getAs(admin, path).status()).as(path).isEqualTo(200);
        }
    }

    @Test
    void adminsListsOnlyAdminsWithGrantedAtFromTheLastGrantAudit() {
        Account first = admin("x7-first@example.com");          // 테스트 준비로 지정: 감사 기록 없음 → grantedAt null
        Account second = user("x7-second@example.com");
        user("x7-plain@example.com");
        Instant beforeGrant = Instant.now().minusSeconds(2);
        assertThat(changeRole(first, second.id(), "ROLE_ADMIN").status()).isEqualTo(200);

        Res r = getAs(first, "/api/v1/admin/admins");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().properties()).hasSize(1);
        JsonNode items = r.json().get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("userId").asLong()).isEqualTo(first.id());
        assertThat(items.get(0).get("email").asString()).isEqualTo(first.email());
        assertThat(items.get(0).get("grantedAt").isNull()).isTrue();
        assertThat(items.get(0).get("nickname").isNull()).isTrue();   // PY Y1: 닉네임 미등록이면 null
        assertThat(items.get(1).get("userId").asLong()).isEqualTo(second.id());
        OffsetDateTime granted = OffsetDateTime.parse(items.get(1).get("grantedAt").asString());
        assertThat(granted.getOffset().getTotalSeconds()).isEqualTo(9 * 3600);
        assertThat(granted.toInstant()).isAfter(beforeGrant).isBefore(Instant.now().plusSeconds(2));
        for (JsonNode item : items) {
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("userId", "email", "nickname", "grantedAt");   // PY Y1: 3 → 4 (nickname)
        }
        assertThat(r.body()).doesNotContain("x7-plain@example.com", "password", "ROLE_USER", "token");

        // 회수 후 다시 승격하면 마지막 승격 시각을 쓴다(회수 기록은 쓰지 않는다)
        String secondJwt = login(second.email());
        audit.insert(first.id(), AdminAuditAction.ROLE_GRANT, "USER", second.id(), Map.of("toRole", "ROLE_ADMIN"),
                Instant.parse("2020-01-01T00:00:00Z"));   // 더 오래된 승격 기록은 무시
        Res again = get("/api/v1/admin/admins", "Authorization", bearer(secondJwt));
        assertThat(OffsetDateTime.parse(again.json().get("items").get(1).get("grantedAt").asString()).toInstant())
                .isEqualTo(granted.toInstant());
    }

    /**
     * PY Y1 (API §9.3 PY 주석, 설계 §5.8): 관리자 목록은 닉네임을 보조 정보로 준다(미등록이면 null). 일반 관리자가 아닌 사용자의 닉네임은 나가지
     * 않고, 권한 판정은 그대로 역할이다(닉네임이 예약어와 무관한 값이어도 일반 사용자는 403).
     */
    @Test
    void adminsListShowsTheNicknameAsSupplementaryInfoOnly() {
        Account admin = admin("y1-admin@example.com");
        Account plain = user("y1-plain@example.com");
        assertThat(patchJson("/api/v1/me", "{\"nickname\":\"운영담당\"}", "Authorization", bearer(admin.jwt()), "If-Match", "\"0\"")
                .status()).isEqualTo(200);
        assertThat(patchJson("/api/v1/me", "{\"nickname\":\"일반사용자\"}", "Authorization", bearer(plain.jwt()), "If-Match", "\"0\"")
                .status()).isEqualTo(200);

        Res r = getAs(admin, "/api/v1/admin/admins");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("items")).singleElement().satisfies(item -> {
            assertThat(item.get("userId").asLong()).isEqualTo(admin.id());
            assertThat(item.get("nickname").asString()).isEqualTo("운영담당");
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("userId", "email", "nickname", "grantedAt");
        });
        assertThat(r.body()).doesNotContain("일반사용자", plain.email());
        Res forbidden = getAs(plain, "/api/v1/admin/admins");
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(forbidden.json().get("code").asString()).isEqualTo("FORBIDDEN");
    }

    @Test
    void auditLogsPageByCreatedAtAndIdDescendingWithoutGapsOrDuplicates() {
        Account admin = admin("x7-admin@example.com");
        Instant same = Instant.parse("2026-12-11T01:02:03.123456Z");
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 4; i++) {   // 같은 시각 4건: id 내림차순으로 정렬돼야 한다
            audit.insert(admin.id(), AdminAuditAction.ROLE_GRANT, "USER", (long) i, Map.of("toRole", "ROLE_ADMIN"), same);
        }
        audit.insert(null, AdminAuditAction.BOOTSTRAP_PROMOTE, "USER", 99L, Map.of("source", "BOOTSTRAP_COMMAND"),
                same.plusSeconds(60));
        audit.insert(admin.id(), AdminAuditAction.ROLE_REVOKE, "USER", 98L, null, same.minusSeconds(60));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id FROM admin_audit_logs ORDER BY created_at DESC, id DESC");
        rows.forEach(row -> expected.add(((Number) row.get("id")).longValue()));

        List<Long> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            Res r = getAs(admin, "/api/v1/admin/audit-logs?limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
            assertThat(r.status()).isEqualTo(200);
            JsonNode body = r.json();
            assertThat(body.properties()).hasSize(3);
            for (JsonNode item : body.get("items")) {
                seen.add(item.get("id").asLong());
                assertThat(item.properties()).extracting(Map.Entry::getKey)
                        .containsExactly("id", "actorUserId", "action", "targetType", "targetId", "detail", "createdAt");
            }
            boolean hasNext = body.get("hasNext").asBoolean();
            cursor = hasNext ? body.get("nextCursor").asString() : null;
            if (!hasNext) {
                assertThat(body.get("nextCursor").isNull()).isTrue();
            }
            pages++;
        } while (cursor != null && pages < 10);
        assertThat(pages).isEqualTo(3);
        assertThat(seen).containsExactlyElementsOf(expected);

        JsonNode first = getAs(admin, "/api/v1/admin/audit-logs?limit=1").json().get("items").get(0);
        assertThat(first.get("action").asString()).isEqualTo("BOOTSTRAP_PROMOTE");
        assertThat(first.get("actorUserId").isNull()).isTrue();
        assertThat(first.get("targetType").asString()).isEqualTo("USER");
        assertThat(first.get("targetId").asLong()).isEqualTo(99L);
        assertThat(first.get("detail").isObject()).isTrue();
        assertThat(first.get("detail").get("source").asString()).isEqualTo("BOOTSTRAP_COMMAND");
        assertThat(OffsetDateTime.parse(first.get("createdAt").asString()).toInstant())
                .isEqualTo(Instant.parse("2026-12-11T01:03:03Z"));   // KST·초 단위 표시
        JsonNode last = getAs(admin, "/api/v1/admin/audit-logs?limit=100").json().get("items").get(5);
        assertThat(last.get("detail").isNull()).isTrue();
    }

    @Test
    void invalidCursorAndLimitAre400() {
        Account admin = admin("x7-admin@example.com");
        for (String q : new String[] {"cursor=not-a-cursor", "cursor=eyJrIjpbXX0", "limit=0", "limit=101", "limit=abc"}) {
            Res r = getAs(admin, "/api/v1/admin/audit-logs?" + q);
            assertThat(r.status()).as(q).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
        Res cursor = getAs(admin, "/api/v1/admin/audit-logs?cursor=not-a-cursor");
        assertThat(cursor.json().get("errors").get(0).get("field").asString()).isEqualTo("cursor");
        assertThat(getAs(admin, "/api/v1/admin/audit-logs?limit=1").status()).isEqualTo(200);
        assertThat(getAs(admin, "/api/v1/admin/audit-logs?limit=100").status()).isEqualTo(200);
    }

    @Test
    void summaryHasOnlyFiveAggregatesIncludingZeroCountsAndServiceModeOff() {
        Account admin = admin("x7-admin@example.com");
        Res empty = getAs(admin, "/api/v1/admin/ops/summary");
        assertThat(empty.status()).isEqualTo(200);
        JsonNode e = empty.json();
        assertThat(e.properties()).extracting(Map.Entry::getKey)
                .containsExactly("userCount", "outboxStatusCounts", "deadCount", "importStatusCounts", "serviceMode");
        assertThat(e.get("userCount").asLong()).isOne();
        assertThat(e.get("outboxStatusCounts").properties()).extracting(Map.Entry::getKey)
                .containsExactly("PENDING", "PROCESSING", "PUBLISHED", "DEAD");
        e.get("outboxStatusCounts").properties().forEach(p -> assertThat(p.getValue().asLong()).isZero());
        assertThat(e.get("importStatusCounts").properties()).extracting(Map.Entry::getKey)
                .containsExactly("PENDING", "PROCESSING", "COMPLETED", "FAILED");
        e.get("importStatusCounts").properties().forEach(p -> assertThat(p.getValue().asLong()).isZero());
        assertThat(e.get("deadCount").asLong()).isZero();
        assertThat(e.get("serviceMode").asString()).isEqualTo("OFF");

        // 다른 사용자의 금융 데이터(거래 설명·금액)와 이메일은 요약에 나오지 않는다
        Account owner = user("x7-owner@example.com");
        jdbcTemplate.update("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, row_fingerprint)
                VALUES (?, 'MANUAL', DATE '2026-12-01', 'x7-secret-memo', 'x7-secret-memo', 777777, 'EXPENSE', 'Groceries',
                    'VARIABLE', 'DEFAULT', repeat('f', 64))""", owner.id());
        insertOutbox(owner.id(), "PENDING");
        insertOutbox(owner.id(), "PENDING");
        insertOutbox(owner.id(), "PUBLISHED");
        insertOutbox(owner.id(), "DEAD");
        insertImport(owner.id(), "FAILED");
        insertImport(owner.id(), "FAILED");

        Res r = getAs(admin, "/api/v1/admin/ops/summary");
        JsonNode s = r.json();
        assertThat(s.get("userCount").asLong()).isEqualTo(2);
        assertThat(s.get("outboxStatusCounts").get("PENDING").asLong()).isEqualTo(2);
        assertThat(s.get("outboxStatusCounts").get("PROCESSING").asLong()).isZero();
        assertThat(s.get("outboxStatusCounts").get("PUBLISHED").asLong()).isOne();
        assertThat(s.get("outboxStatusCounts").get("DEAD").asLong()).isOne();
        assertThat(s.get("deadCount").asLong()).isOne();
        assertThat(s.get("importStatusCounts").get("FAILED").asLong()).isEqualTo(2);
        assertThat(s.get("importStatusCounts").get("PENDING").asLong()).isZero();
        assertThat(r.body()).doesNotContain("x7-secret-memo", "777777", owner.email(), admin.email(), "Groceries");
    }

    private void insertOutbox(long userId, String status) {
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status, dead_at)
                VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested', '{}', ?,
                        CASE WHEN ? = 'DEAD' THEN now() END)""", userId, status, status);
    }

    private void insertImport(long userId, String status) {
        jdbcTemplate.update("INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status) "
                + "VALUES (?, 'KAGGLE_SAMPLE', 'x7.csv', repeat('b', 64), 'x7.csv', ?)", userId, status);
    }

    @Test
    void auditRecordsAndResponsesNeverContainSecrets() {
        Account admin = admin("x7-admin@example.com");
        Account target = user("x7-target@example.com");
        assertThat(changeRole(admin, target.id(), "ROLE_ADMIN").status()).isEqualTo(200);
        String hash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, target.id());
        String stored = String.join("\n", jdbcTemplate.queryForList("SELECT coalesce(detail::text, '') FROM admin_audit_logs",
                String.class));
        assertThat(stored).doesNotContain(admin.email(), target.email(), PASSWORD, hash, admin.jwt(), target.jwt(), "Bearer");
        Res logs = getAs(admin, "/api/v1/admin/audit-logs");
        assertThat(logs.body()).doesNotContain(admin.email(), target.email(), PASSWORD, hash, admin.jwt(), target.jwt());
    }
}
