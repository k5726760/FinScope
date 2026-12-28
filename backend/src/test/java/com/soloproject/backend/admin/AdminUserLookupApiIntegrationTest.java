package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (2026-12-26, SPEC §10.5, API §9.3): {@code GET /api/v1/admin/users/{userId}}. 실제 HTTP + 테스트 전용 DB.
 * 응답 범위, 없는 회원·탈퇴 회원의 같은 404, 권한, 요청 제한, 캐시 금지, 로그, DB 불변, 확인 뒤 상태가 바뀐 경우의 최종 재검증을 본다.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminUserLookupApiIntegrationTest extends AdminApiTestSupport {

    private Res lookup(Account actor, Object id) {
        return get("/api/v1/admin/users/" + id, "Authorization", bearer(actor.jwt()));
    }

    private static void assertNotCached(Res r) {
        assertThat(r.header("cache-control")).contains("no-store");
    }

    /** 사용자·감사·이벤트·토큰 행 전체의 해시(조회로 아무것도 바뀌지 않았는지) */
    private List<Map<String, Object>> snapshot() {
        return jdbcTemplate.queryForList("""
                SELECT (SELECT md5(coalesce(string_agg(u::text, '|' ORDER BY id), '')) FROM users u) AS users,
                       (SELECT count(*) FROM admin_audit_logs) AS audits,
                       (SELECT count(*) FROM outbox_events) AS events,
                       (SELECT md5(coalesce(string_agg(t::text, '|' ORDER BY id), '')) FROM account_tokens t) AS tokens""");
    }

    @Test
    void returnsOnlyFourFieldsForEachStateAndChangesNothing(CapturedOutput output) {
        Account admin = admin("p710-admin@example.com");
        Account target = user("p710-target@example.com");
        Account unverified = unverified("p710-unverified@example.com");
        List<Map<String, Object>> before = snapshot();

        Res r = lookup(admin, target.id());
        assertThat(r.status()).isEqualTo(200);
        assertNotCached(r);
        JsonNode body = r.json();
        assertThat(body.properties()).extracting(Map.Entry::getKey).containsExactly("userId", "email", "role", "emailVerified");
        assertThat(body.get("userId").asLong()).isEqualTo(target.id());
        assertThat(body.get("email").asString()).isEqualTo(target.email());
        assertThat(body.get("role").asString()).isEqualTo("ROLE_USER");
        assertThat(body.get("emailVerified").asBoolean()).isTrue();
        assertThat(lookup(admin, unverified.id()).json().get("emailVerified").asBoolean()).isFalse();
        assertThat(lookup(admin, admin.id()).json().get("role").asString()).isEqualTo("ROLE_ADMIN");

        assertThat(snapshot()).isEqualTo(before);
        assertThat(output.getAll().lines().filter(l -> l.contains("admin user lookup")))
                .hasSize(3).allSatisfy(l -> assertThat(l).contains("actorUserId=" + admin.id()).doesNotContain("@example.com", "ROLE_"))
                .anySatisfy(l -> assertThat(l).contains("targetUserId=" + target.id()));
    }

    @Test
    void missingAndWithdrawnUsersAreTheSame404() {
        Account admin = admin("p710-admin@example.com");
        Account gone = user("p710-gone@example.com");
        assertThat(postJson("/api/v1/me/withdrawal", json("currentPassword", PASSWORD), "Authorization", bearer(gone.jwt())).status())
                .isEqualTo(204);

        for (long id : new long[] {gone.id(), 999_999_999L, 0L, -1L}) {
            Res r = lookup(admin, id);
            assertThat(r.status()).as("id " + id).isEqualTo(404);
            assertThat(r.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
            assertThat(r.json().get("message").asString()).isEqualTo("회원을 찾을 수 없습니다. 회원 번호를 확인해 주세요.");
            assertNotCached(r);
        }
        Res bad = lookup(admin, "abc");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void onlyCurrentAdminsCanLookUp() {
        Account admin = admin("p710-admin@example.com");
        Account member = user("p710-member@example.com");
        assertThat(get("/api/v1/admin/users/" + member.id()).status()).isEqualTo(401);
        Res denied = lookup(member, admin.id());
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.json().get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(denied.body()).doesNotContain(admin.email());

        // 권한이 회수되면 그 회원의 조회도 부여 요청도 거부된다
        jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id = ?", admin.id());
        assertThat(lookup(admin, member.id()).status()).isEqualTo(403);
        assertThat(changeRole(admin, member.id(), "ROLE_ADMIN").status()).isEqualTo(403);
        assertThat(role(member.id())).isEqualTo("ROLE_USER");
    }

    /** P7-11B: 정상 회수 API로 권한을 잃은 관리자가 회수 전에 받은 로그인으로 조회하면 권한 확인(403) 전에 세션이 거부된다(401) */
    @Test
    void aLoginIssuedBeforeTheRoleWasRevokedCannotLookUpAnyone() {
        Account admin = admin("p711-admin@example.com");
        Account revoked = admin("p711-revoked@example.com");
        Account member = user("p711-member@example.com");
        assertThat(lookup(revoked, member.id()).status()).isEqualTo(200);
        assertThat(changeRole(admin, revoked.id(), "ROLE_USER").json().get("changed").asBoolean()).isTrue();
        List<Map<String, Object>> before = snapshot();
        int counted = RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.ADMIN_USER_LOOKUP_USER, String.valueOf(revoked.id()));

        for (Object id : new Object[] {member.id(), revoked.id(), 999_999_999L}) {
            Res r = lookup(revoked, id);
            assertThat(r.status()).as("id " + id).isEqualTo(401);
            assertThat(r.json().get("code").asString()).isEqualTo("UNAUTHORIZED");
            assertThat(r.body()).doesNotContain("@example.com", "ROLE_");
            assertNotCached(r);
        }

        assertThat(counted).isEqualTo(1);
        assertThat(RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.ADMIN_USER_LOOKUP_USER, String.valueOf(revoked.id())))
                .isEqualTo(counted);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(lookup(admin, member.id()).status()).isEqualTo(200);      // 다른 관리자의 권한과 로그인은 그대로다
    }

    @Test
    void theTwentyFirstTryIs429IncludingMissingUsersAndOtherAdminsAreNotAffected() {
        Account admin = admin("p710-admin@example.com");
        Account other = admin("p710-other@example.com");
        RateLimiterTestAccess.reset(rateLimiter);
        for (int i = 0; i < 10; i++) {
            assertThat(lookup(admin, other.id()).status()).isEqualTo(200);
            assertThat(lookup(admin, 900_000_000L + i).status()).isEqualTo(404);
        }
        Res limited = lookup(admin, other.id());
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(Long.parseLong(limited.header("retry-after"))).isBetween(1L, 900L);
        assertThat(limited.body()).doesNotContain(other.email());
        assertNotCached(limited);

        assertThat(lookup(other, admin.id()).status()).isEqualTo(200);
        assertThat(getAdmins(admin)).isEqualTo(200);   // 다른 관리자 기능은 막히지 않는다
    }

    private int getAdmins(Account a) {
        return get("/api/v1/admin/admins", "Authorization", bearer(a.jwt())).status();
    }

    @Test
    void theRoleChangeRechecksTheTargetAfterTheLookup() {
        Account admin = admin("p710-admin@example.com");
        Account gone = user("p710-gone@example.com");
        Account unverified = unverified("p710-unverified@example.com");
        Account target = user("p710-target@example.com");
        for (Account a : new Account[] {gone, unverified, target}) {
            assertThat(lookup(admin, a.id()).status()).isEqualTo(200);
        }

        // 확인한 뒤 탈퇴
        assertThat(postJson("/api/v1/me/withdrawal", json("currentPassword", PASSWORD), "Authorization", bearer(gone.jwt())).status())
                .isEqualTo(204);
        long audits = auditCount();
        assertThat(changeRole(admin, gone.id(), "ROLE_ADMIN").status()).isEqualTo(404);
        // 미인증 회원
        Res rejected = changeRole(admin, unverified.id(), "ROLE_ADMIN");
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.json().get("code").asString()).isEqualTo("TARGET_EMAIL_NOT_VERIFIED");
        assertThat(auditCount()).isEqualTo(audits);
        assertThat(adminCount()).isOne();

        // 정상 부여: 세션 무효화와 감사 기록 1건, 다시 부여하면 아무것도 바뀌지 않는다
        long version = tokenVersion(target.id());
        assertThat(changeRole(admin, target.id(), "ROLE_ADMIN").json().get("changed").asBoolean()).isTrue();
        assertThat(tokenVersion(target.id())).isEqualTo(version + 1);
        assertThat(tokenWorks(target.jwt())).isFalse();
        assertThat(auditCount()).isEqualTo(audits + 1);
        assertThat(lookup(admin, target.id()).json().get("role").asString()).isEqualTo("ROLE_ADMIN");
        assertThat(changeRole(admin, target.id(), "ROLE_ADMIN").json().get("changed").asBoolean()).isFalse();
        assertThat(auditCount()).isEqualTo(audits + 1);
        assertThat(tokenVersion(target.id())).isEqualTo(version + 1);
    }
}
