package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;

/**
 * 감사 원자성 (PX X9 E1·E2·E6): 점검 모드·점검 안내 변경 뒤의 감사 INSERT가 실패하면 변경도 롤백되고, 같은 인스턴스의 상태 캐시도 바뀌지 않는다
 * (커밋 후에만 반영). 응답은 500이고 내부 정보가 없다. 감사 저장소만 테스트용 spy로 바꾼다(운영 코드 불변).
 */
class MaintenanceAtomicityIntegrationTest extends MaintenanceApiTestSupport {

    @MockitoSpyBean
    private AdminAuditLogRepository audit;

    @Test
    void auditFailureRollsBackEveryChangeAndLeavesTheCacheUnchanged() {
        Account admin = admin("x9-admin@example.com");
        Account user = user("x9-user@example.com");
        Instant start = clock.instant().plusSeconds(3600);
        Res created = postJson(WINDOWS, windowBody("점검", "본문", start, start.plusSeconds(3600)), auth(admin));
        assertThat(created.status()).isEqualTo(201);
        long id = created.json().get("id").asLong();
        assertThat(get("/api/v1/me/alerts", auth(user)).status()).isEqualTo(200);   // 캐시: OFF
        Map<String, Object> modeBefore = modeRow();
        Map<String, Object> windowBefore = jdbcTemplate.queryForMap("SELECT * FROM maintenance_windows WHERE id = ?", id);
        long audits = auditCount();

        doThrow(new IllegalStateException("simulated audit failure")).when(audit)
                .insert(any(), any(AdminAuditAction.class), anyString(), anyLong(), anyMap(), any());
        List<Res> responses = List.of(putMode(admin, "\"0\"", modeBody(true, "점검", null)),
                postJson(WINDOWS, windowBody("새 점검", "본문", start, start.plusSeconds(60)), auth(admin)),
                putJson(WINDOWS + "/" + id, windowBody("바꿈", "본문", start, start.plusSeconds(60)), auth(admin, "If-Match", "\"0\"")),
                postJson(WINDOWS + "/" + id + "/cancel", "", auth(admin, "If-Match", "\"0\"")));
        for (Res r : responses) {
            assertThat(r.status()).as(r.body()).isEqualTo(500);
            assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(r.body()).doesNotContain("simulated", "IllegalState", "admin_audit_logs", "service_mode", "maintenance_windows");
        }
        assertThat(modeRow()).isEqualTo(modeBefore);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM maintenance_windows WHERE id = ?", id)).isEqualTo(windowBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM maintenance_windows", Long.class)).isOne();
        assertThat(auditCount()).isEqualTo(audits);
        // 롤백된 ON은 캐시에 들어가지 않는다(TTL 안에서 그대로 OFF, DB도 OFF)
        assertThat(get("/api/v1/me/alerts", auth(user)).status()).isEqualTo(200);
        assertThat(get(STATUS).json().get("mode").asString()).isEqualTo("OFF");
    }
}
