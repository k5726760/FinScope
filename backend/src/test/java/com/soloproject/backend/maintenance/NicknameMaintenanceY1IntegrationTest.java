package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/**
 * 통합 테스트 (PY Y1, SPEC §10.7 PY 주석, 설계 §7.6): 닉네임 수정은 이메일 인증 예외이지만 점검 허용 목록에 없어 점검 {@code ON}·{@code UNKNOWN}
 * 에서 503이고 아무것도 바뀌지 않는다. 점검 허용 3개(내 정보 조회·모든 기기 로그아웃·비밀번호 변경)는 그대로 허용, 판정 순서 401 → 503.
 */
class NicknameMaintenanceY1IntegrationTest extends MaintenanceApiTestSupport {

    private Res patchNickname(Account a) {
        return patchJson("/api/v1/me", "{\"nickname\":\"핀플래너\"}", auth(a, "If-Match", "\"0\""));
    }

    private String nickname(long id) {
        return jdbcTemplate.queryForObject("SELECT coalesce(nickname, 'NULL') || ':' || profile_version FROM users WHERE id = ?",
                String.class, id);
    }

    @Test
    void nicknameEditIsBlockedWhileMaintenanceIsOnButMeStaysAvailable() {
        Account admin = admin("y1-maint-admin@example.com");
        Account verified = user("y1-maint-user@example.com");
        Account unverified = unverifiedUser("y1-maint-unverified@example.com");
        switchMode(admin, true, "점검 중입니다.", Instant.now().plusSeconds(600));

        for (Account a : new Account[] {verified, unverified, admin}) {
            Res r = patchNickname(a);
            assertThat(r.status()).as(a.email()).isEqualTo(503);
            assertThat(r.json().get("code").asString()).isEqualTo("SERVICE_MAINTENANCE");
            assertThat(r.header("Retry-After")).isNotNull();
            assertThat(nickname(a.id())).isEqualTo("NULL:0");
            assertThat(get("/api/v1/me", auth(a)).status()).as(a.email()).isEqualTo(200);   // 점검 허용 그대로
        }
        // 401이 503보다 먼저
        Res anonymous = patchJson("/api/v1/me", "{\"nickname\":\"핀플래너\"}", "If-Match", "\"0\"");
        assertThat(anonymous.status()).isEqualTo(401);

        switchMode(admin, false, null, null);
        assertThat(patchNickname(verified).status()).isEqualTo(200);
        assertThat(nickname(verified.id())).isEqualTo("핀플래너:1");
    }

    @Test
    void nicknameEditIsBlockedWhenTheModeIsUnknown() {
        Account verified = user("y1-unknown@example.com");
        makeStatusUnknown();
        Res r = patchNickname(verified);
        assertThat(r.status()).isEqualTo(503);
        assertThat(r.json().get("code").asString()).isEqualTo("SERVICE_STATUS_UNAVAILABLE");
        assertThat(nickname(verified.id())).isEqualTo("NULL:0");
        assertThat(get("/api/v1/me", auth(verified)).status()).isEqualTo(200);
    }
}
