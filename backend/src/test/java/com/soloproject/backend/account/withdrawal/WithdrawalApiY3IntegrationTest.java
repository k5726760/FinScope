package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.account.profile.image.ProfileImageTestAccess;
import com.soloproject.backend.support.ProfileImageFixtures;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PY Y3, SPEC §11.4, API §10.4, 설계 §5.7·§6·§10.3): {@code POST /api/v1/me/withdrawal}.
 * <ul>
 *   <li>성공: 204·본문 없음, 사용자 데이터 표 9개 전수 0건(환불 쌍·진행 중 복구 포함), 업로드 원본·사진 파일 삭제, 기존 JWT 모든 API 401·재전송 401,
 *       로그인 {@code INVALID_CREDENTIALS}, 계정 토큰 무효, 같은 이메일 재가입(새 id·데이터·닉네임·사진 없음)</li>
 *   <li>보존: 다른 사용자 데이터·파일 불변, 공지·점검 안내·점검 모드·기존 감사 보존(작성자·행위자 SET NULL), {@code processed_events} 불변,
 *       {@code ACCOUNT_WITHDRAWAL} 1건(허용 항목만, 서버 생성 requestId만)</li>
 *   <li>정책·오류: 미인증 허용, 잘못된 비밀번호·입력·인증 실패 시 불변·감사 없음, 마지막 관리자 409(다른 관리자 있으면 204)</li>
 *   <li>실패 주입: 감사 INSERT 실패·DELETE 실패·DELETE 뒤 실패 → 전부 롤백(사용자·데이터·파일·감사 불변). 커밋 후 파일 삭제 실패 → 204, 파일 남음</li>
 *   <li>경로 무결성: 저장 폴더 밖을 가리키는 업로드 경로는 지우지 않는다</li>
 * </ul>
 */
class WithdrawalApiY3IntegrationTest extends WithdrawalTestSupport {

    private static final List<String> RETAINED = List.of("notices", "maintenance_windows", "service_mode", "processed_events");

    private void assertGone(Account a, Seeded s) {
        assertThat(userExists(a.id())).isFalse();
        for (String t : USER_TABLES) {
            assertThat(count(t, a.id())).as(t).isZero();
        }
        for (String f : s.csvFiles()) {
            assertThat(importFileStorage.exists(f)).as("csv").isFalse();
        }
        assertNoFile(photoPath(s.photoKey()));
    }

    private void assertUnchanged(Account a, Map<String, String> before, Seeded s) {
        assertThat(userDigest(a.id())).isEqualTo(before);
        for (String f : s.csvFiles()) {
            assertThat(importFileStorage.exists(f)).as("csv").isTrue();
        }
        assertThat(photoPath(s.photoKey())).exists();
        assertThat(withdrawalAudits(a.id())).isZero();
    }

    @Test
    void successDeletesEverythingOfTheUserOnlyAndKeepsSharedRecords() {
        Account admin = admin("y3-admin@example.com");
        Account other = admin("y3-other-admin@example.com");
        Seeded mine = seed(admin);
        Seeded theirs = seed(other);
        // 이 관리자가 작성한 공지·점검 안내·점검 모드와 기존 감사(행위자)
        jdbcTemplate.update("""
                INSERT INTO notices (title, body, status, created_by, updated_by, created_at, updated_at)
                VALUES ('y3 공지', '본문', 'DRAFT', ?, ?, now(), now())""", admin.id(), admin.id());
        jdbcTemplate.update("""
                INSERT INTO maintenance_windows (title, body, scheduled_start_at, scheduled_end_at, status, created_by, updated_by,
                    created_at, updated_at)
                VALUES ('y3 점검', '본문', now() + interval '1 day', now() + interval '2 days', 'SCHEDULED', ?, ?, now(), now())""",
                admin.id(), admin.id());
        jdbcTemplate.update("UPDATE service_mode SET updated_by = ? WHERE id = 1", admin.id());
        jdbcTemplate.update("""
                INSERT INTO admin_audit_logs (actor_user_id, action, target_type, target_id, detail, created_at)
                VALUES (?, 'ROLE_GRANT', 'USER', ?, '{"source":"API"}'::jsonb, now())""", admin.id(), other.id());
        jdbcTemplate.update("INSERT INTO processed_events (event_id, consumer, processed_at) VALUES (gen_random_uuid(), 'y3', now())");
        Map<String, String> otherBefore = userDigest(other.id());
        long auditsBefore = jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class);
        String processedBefore = tableDigest("processed_events");

        Res r = withdraw(admin, PASSWORD);

        assertThat(r.status()).as(r.body()).isEqualTo(204);
        assertThat(r.body()).isEmpty();
        assertGone(admin, mine);
        // 다른 사용자: 행·파일 그대로
        assertThat(userDigest(other.id())).isEqualTo(otherBefore);
        for (String f : theirs.csvFiles()) {
            assertThat(importFileStorage.exists(f)).isTrue();
        }
        assertThat(photoPath(theirs.photoKey())).exists();
        // 보존 + 작성자·행위자 SET NULL
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notices WHERE title = 'y3 공지' AND created_by IS NULL "
                + "AND updated_by IS NULL", Long.class)).isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows WHERE title = 'y3 점검' AND created_by IS NULL "
                + "AND updated_by IS NULL", Long.class)).isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT updated_by FROM service_mode WHERE id = 1", Long.class)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ROLE_GRANT' AND actor_user_id IS NULL "
                + "AND target_id = ?", Long.class, other.id())).isOne();
        assertThat(tableDigest("processed_events")).isEqualTo(processedBefore);
        // 감사 1건 추가
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class)).isEqualTo(auditsBefore + 1);
        assertThat(withdrawalAudits(admin.id())).isOne();
        // 남은 관리자는 1명(다른 관리자가 있으므로 허용)
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE role = 'ROLE_ADMIN'", Long.class)).isOne();
    }

    @Test
    void theAuditRowHasOnlyTheAllowedDetailAndNeverTheClientRequestId() throws Exception {
        Account a = verified("y3-audit@example.com");
        jdbcTemplate.update("UPDATE users SET nickname = '탈퇴예정' WHERE id = ?", a.id());
        Seeded s = seed(a);
        String createdAt = jdbcTemplate.queryForObject(
                "SELECT to_char(created_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD\"T\"HH24:MI:SS') || '+09:00' FROM users WHERE id = ?",
                String.class, a.id());

        Res r = withdraw(a, PASSWORD, "X-Request-Id", "client-supplied-y3-id");   // 클라이언트 ID는 저장하지 않는다
        assertThat(r.status()).isEqualTo(204);

        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT actor_user_id, target_type, target_id, detail::text AS detail "
                + "FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL'");
        assertThat(row.get("actor_user_id")).isNull();
        assertThat(row.get("target_type")).isEqualTo("USER");
        assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(a.id());
        JsonNode detail = JSON.readTree((String) row.get("detail"));
        assertThat(detail.propertyNames()).containsExactlyInAnyOrder("source", "role", "userCreatedAt");
        assertThat(detail.get("source").asString()).isEqualTo("API");
        assertThat(detail.get("role").asString()).isEqualTo("ROLE_USER");
        assertThat(detail.get("userCreatedAt").asString()).isEqualTo(createdAt);
        String text = (String) row.get("detail");
        assertThat(text).doesNotContain(a.email(), "탈퇴예정", PASSWORD, "$2", s.photoKey(), s.csvFiles().get(0), "client-supplied",
                "y3-manual", "Amazon");

        // 서버가 만든 요청 ID는 저장한다(헤더 없음 → 서버 생성)
        Account b = verified("y3-audit-b@example.com");
        Res rb = withdraw(b, PASSWORD);
        assertThat(rb.status()).isEqualTo(204);
        String serverId = rb.header("X-Request-Id");
        JsonNode db = JSON.readTree(jdbcTemplate.queryForObject(
                "SELECT detail::text FROM admin_audit_logs WHERE action = 'ACCOUNT_WITHDRAWAL' AND target_id = ?", String.class, b.id()));
        assertThat(db.get("requestId").asString()).isEqualTo(serverId);
    }

    @Test
    void afterWithdrawalTheOldTokenLoginAndAccountTokensAreDeadAndTheEmailCanSignUpAgain() {
        Account a = verified("y3-again@example.com");
        Seeded s = seed(a);
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);

        for (String[] e : new String[][] {{"GET", "/api/v1/me"}, {"GET", "/api/v1/me/transactions"}, {"GET", "/api/v1/me/financial-profile"},
                {"GET", "/api/v1/me/profile-image"}, {"POST", "/api/v1/me/logout-all"}}) {
            Res res = "GET".equals(e[0]) ? get(e[1], auth(a)) : postJson(e[1], "", auth(a));
            assertThat(res.status()).as(e[1]).isEqualTo(401);
            assertThat(res.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
        Res resend = withdraw(a, PASSWORD);                                       // 재전송
        assertThat(resend.status()).isEqualTo(401);
        assertThat(resend.json().get("message").asString()).isEqualTo("로그인이 필요합니다.");
        Res login = postJson("/api/v1/auth/login", signupJson(a.email(), PASSWORD));
        assertThat(login.status()).isEqualTo(401);
        assertThat(login.json().get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Long.class)).isZero();

        // 같은 이메일 재가입: 새 id, 이전 데이터·닉네임·사진과 연결되지 않음
        Res signup = postJson("/api/v1/auth/signup", signupJson(a.email(), PASSWORD));
        assertThat(signup.status()).as(signup.body()).isEqualTo(201);
        long newId = userId(a.email());
        assertThat(newId).isNotEqualTo(a.id());
        for (String t : USER_TABLES) {
            if (!"account_tokens".equals(t)) {                                     // 가입 인증 메일 토큰만 새로 생긴다
                assertThat(count(t, newId)).as(t).isZero();
            }
        }
        assertThat(jdbcTemplate.queryForMap("SELECT nickname, profile_image_key, role FROM users WHERE id = ?", newId))
                .containsEntry("nickname", null).containsEntry("profile_image_key", null).containsEntry("role", "ROLE_USER");
        Account again = new Account(newId, a.email(), login(a.email()));
        assertThat(get("/api/v1/me/profile-image", auth(again)).status()).isEqualTo(204);
        assertThat(withdrawalAudits(a.id())).isOne();
        assertThat(s.csvFiles()).noneMatch(importFileStorage::exists);
    }

    @Test
    void anUnverifiedUserCanWithdraw() {
        Account a = unverified("y3-unverified@example.com");
        Res r = withdraw(a, PASSWORD);
        assertThat(r.status()).as(r.body()).isEqualTo(204);
        assertThat(userExists(a.id())).isFalse();
        assertThat(withdrawalAudits(a.id())).isOne();
    }

    @Test
    void failuresBeforeTheTransactionChangeNothingAndWriteNoAudit() {
        Account a = verified("y3-fail@example.com");
        Seeded s = seed(a);
        Map<String, String> before = userDigest(a.id());

        Res wrong = withdraw(a, WRONG);
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.json().get("code").asString()).isEqualTo("CURRENT_PASSWORD_MISMATCH");
        assertThat(wrong.json().get("message").asString()).isEqualTo("현재 비밀번호가 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(wrong.body()).doesNotContain(WRONG, PASSWORD);

        Res missing = postJson(PATH, "{}", auth(a));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(missing.json().get("errors").get(0).get("field").asString()).isEqualTo("currentPassword");
        assertThat(missing.json().get("errors").get(0).get("message").asString()).isEqualTo("현재 비밀번호를 입력해 주세요.");
        Res nul = postJson(PATH, "{\"currentPassword\":null}", auth(a));
        assertThat(nul.status()).isEqualTo(400);
        Res unknown = postJson(PATH, json("currentPassword", PASSWORD, "userId", 999), auth(a));   // 대상 지정 필드 거부
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        Res notJson = postJson(PATH, "[]", auth(a));
        assertThat(notJson.status()).isEqualTo(400);

        Res anonymous = postJson(PATH, json("currentPassword", PASSWORD));
        assertThat(anonymous.status()).isEqualTo(401);
        Res badJwt = postJson(PATH, json("currentPassword", PASSWORD), "Authorization", "Bearer not-a-jwt");
        assertThat(badJwt.status()).isEqualTo(401);
        Res getMethod = get(PATH, auth(a));
        assertThat(getMethod.status()).isNotEqualTo(204);

        assertUnchanged(a, before, s);
        assertThat(allWithdrawalAudits()).isZero();
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);                 // 같은 토큰은 여전히 유효했다
    }

    @Test
    void theLastAdminCannotWithdrawAndNothingChangesButWithAnotherAdminItWorks() {
        Account only = admin("y3-only-admin@example.com");
        Seeded s = seed(only);
        Map<String, String> before = userDigest(only.id());

        Res r = withdraw(only, PASSWORD);

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("LAST_ADMIN_REQUIRED");
        assertThat(r.json().get("message").asString())
                .isEqualTo("관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 탈퇴해 주세요.");
        assertUnchanged(only, before, s);
        assertThat(get("/api/v1/me", auth(only)).status()).isEqualTo(200);        // 토큰도 그대로

        Account second = admin("y3-second-admin@example.com");
        assertThat(withdraw(only, PASSWORD).status()).isEqualTo(204);
        assertThat(withdraw(second, PASSWORD).status()).isEqualTo(409);            // 이제 남은 한 명
        assertThat(userExists(second.id())).isTrue();
    }

    @Test
    void auditInsertFailureDeleteFailureAndFailureAfterDeleteRollBackEverything() {
        Account a = verified("y3-rollback@example.com");
        Seeded s = seed(a);
        Map<String, String> before = userDigest(a.id());
        long audits = jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class);
        String[] points = {"beforeAudit", "beforeDelete", "afterDelete"};
        for (String point : points) {
            WithdrawalTestHooks.install(withdrawalWriter,
                    "beforeAudit".equals(point) ? id -> { throw new IllegalStateException("injected audit failure"); } : null,
                    "beforeDelete".equals(point) ? id -> { throw new IllegalStateException("injected delete failure"); } : null,
                    "afterDelete".equals(point) ? id -> { throw new IllegalStateException("injected failure after delete"); } : null);

            Res r = withdraw(a, PASSWORD);

            assertThat(r.status()).as(point).isEqualTo(500);
            assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(r.body()).doesNotContain("injected", "Exception");
            assertUnchanged(a, before, s);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs", Long.class)).as(point).isEqualTo(audits);
            assertThat(get("/api/v1/me", auth(a)).status()).as(point).isEqualTo(200);
        }
        WithdrawalTestHooks.clear(withdrawalWriter);
        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);
        assertGone(a, s);
    }

    @Test
    void aFileDeleteFailureAfterCommitStillAnswers204AndLeavesTheFileForCleanup() {
        Account a = verified("y3-file-fail@example.com");
        Seeded s = seed(a);
        ProfileImageTestAccess.failDeletes(profileImageStorage, true);

        Res r = withdraw(a, PASSWORD);

        assertThat(r.status()).isEqualTo(204);
        assertThat(userExists(a.id())).isFalse();                                   // DB 삭제는 커밋됨(롤백으로 보고하지 않음)
        assertThat(withdrawalAudits(a.id())).isOne();
        assertThat(photoPath(s.photoKey())).exists();                               // 남은 사진 → 고아 정리 대상(DB 참조 없음)
        assertThat(jdbcTemplate.queryForObject("SELECT EXISTS(SELECT 1 FROM users WHERE profile_image_key = ?)", Boolean.class,
                s.photoKey())).isFalse();
        assertThat(s.csvFiles()).noneMatch(importFileStorage::exists);              // 다른 파일 삭제는 계속 진행
    }

    @Test
    void missingFilesAndPathsOutsideTheStorageFolderDoNotBreakWithdrawalAndAreNotTouched() throws Exception {
        Account a = verified("y3-paths@example.com");
        Seeded s = seed(a);
        Files.delete(photoPath(s.photoKey()));                                      // 이미 없는 사진
        Path outsideDir = Path.of("build", "y3-withdrawal-outside").toAbsolutePath().normalize();
        Files.createDirectories(outsideDir);
        Path victim = outsideDir.resolve("victim.csv");
        Files.writeString(victim, "do-not-delete");
        try {
            jdbcTemplate.update("""
                    INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status)
                    VALUES (?, 'KAGGLE_SAMPLE', 'x.csv', repeat('c', 64), '../y3-withdrawal-outside/victim.csv', 'FAILED')""", a.id());

            Res r = withdraw(a, PASSWORD);

            assertThat(r.status()).isEqualTo(204);
            assertThat(userExists(a.id())).isFalse();
            assertThat(victim).exists().hasContent("do-not-delete");                // 저장 폴더 밖은 지우지 않는다
            assertThat(s.csvFiles()).noneMatch(importFileStorage::exists);
        } finally {
            Files.deleteIfExists(victim);
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    void theWithdrawalSucceedsWhilePhotoOfAnotherUserStays() {
        Account a = verified("y3-photo-a@example.com");
        Account b = verified("y3-photo-b@example.com");
        Res pa = putMultipartFile("/api/v1/me/profile-image", "a.png", "image/png", ProfileImageFixtures.png(64, 64, java.awt.Color.RED),
                false, auth(a, "If-Match", "\"0\""));
        Res pb = putMultipartFile("/api/v1/me/profile-image", "b.png", "image/png", ProfileImageFixtures.png(64, 64, java.awt.Color.GREEN),
                false, auth(b, "If-Match", "\"0\""));
        assertThat(pa.status()).isEqualTo(200);
        assertThat(pb.status()).isEqualTo(200);
        Map<String, String> keys = new LinkedHashMap<>();
        for (Account x : List.of(a, b)) {
            keys.put(x.email(), jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, x.id()));
        }

        assertThat(withdraw(a, PASSWORD).status()).isEqualTo(204);

        assertNoFile(photoPath(keys.get(a.email())));
        assertThat(photoPath(keys.get(b.email()))).exists();
        assertThat(getBytes("/api/v1/me/profile-image", auth(b)).status()).isEqualTo(200);
    }
}
