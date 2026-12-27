package com.soloproject.backend.admin;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.admin.dto.AdminList;
import com.soloproject.backend.admin.dto.AdminUserView;
import com.soloproject.backend.admin.dto.AuditLogPage;
import com.soloproject.backend.admin.dto.OpsSummary;
import com.soloproject.backend.global.config.TimeConfig;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 관리자 조회 4종 (API §9.3, SPEC §10.5). 다른 사용자의 금융 데이터(거래·프로필·잔액·알림·분석 결과)를 읽지 않으며 그 리포지토리에 의존하지 않는다.
 * 운영 요약은 집계 5종만 준다(사용자별 금액·이메일·거래 정보 없음). 관리자 목록은 관리자 본인들의 id·이메일·닉네임(PY Y1, 보조 정보)·지정 시각만
 * 준다. 닉네임은 표시용이며 권한 판정·대상 지정은 계속 userId·role이다.
 */
@Service
public class AdminQueryService {

    static final List<String> OUTBOX_STATUSES = List.of("PENDING", "PROCESSING", "PUBLISHED", "DEAD");
    static final List<String> IMPORT_STATUSES = List.of("PENDING", "PROCESSING", "COMPLETED", "FAILED");

    private final JdbcTemplate jdbc;
    private final AdminAuditLogRepository audit;
    private final ServiceModeReader serviceMode;
    private final JsonMapper jsonMapper;

    public AdminQueryService(JdbcTemplate jdbc, AdminAuditLogRepository audit, ServiceModeReader serviceMode,
                             JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.serviceMode = serviceMode;
        this.jsonMapper = jsonMapper;
    }

    /** {@code grantedAt} = 마지막 ROLE_GRANT·BOOTSTRAP_PROMOTE 감사 기록 시각(없으면 null). id 오름차순 */
    @Transactional(readOnly = true)
    public AdminList admins() {
        List<AdminList.Item> items = jdbc.query("""
                SELECT u.id, u.email, u.nickname,
                       (SELECT max(l.created_at) FROM admin_audit_logs l
                         WHERE l.target_type = 'USER' AND l.target_id = u.id
                           AND l.action IN ('ROLE_GRANT', 'BOOTSTRAP_PROMOTE')) AS granted_at
                  FROM users u
                 WHERE u.role = 'ROLE_ADMIN'
                 ORDER BY u.id
                """, (rs, n) -> {
            OffsetDateTime granted = rs.getObject("granted_at", OffsetDateTime.class);
            return new AdminList.Item(rs.getLong("id"), rs.getString("email"), rs.getString("nickname"),
                    granted == null ? null : display(granted.toInstant()));
        });
        return new AdminList(items);
    }

    /** 권한 부여 전 확인할 회원 한 명. 요청 제한과 로그는 {@link AdminUserLookupService}가 먼저 처리한다 */
    @Transactional(readOnly = true)
    public Optional<AdminUserView> user(long userId) {
        return jdbc.query("SELECT id, email, role, email_verified_at IS NOT NULL AS email_verified FROM users WHERE id = ?",
                (rs, n) -> new AdminUserView(rs.getLong("id"), rs.getString("email"), rs.getString("role"), rs.getBoolean("email_verified")),
                userId).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public AuditLogPage auditLogs(int limit, String cursor) {
        AdminAuditCursor.Key key = AdminAuditCursor.decode(jsonMapper, cursor);
        List<AdminAuditLogRepository.AuditRow> rows = audit.list(key == null ? null : key.createdAt(),
                key == null ? null : key.id(), limit + 1);
        boolean hasNext = rows.size() > limit;
        List<AdminAuditLogRepository.AuditRow> page = hasNext ? rows.subList(0, limit) : rows;
        List<AuditLogPage.Item> items = page.stream()
                .map(r -> new AuditLogPage.Item(r.id(), r.actorUserId(), r.action(), r.targetType(), r.targetId(),
                        r.detailJson() == null ? null : readDetail(r.detailJson()), display(r.createdAt())))
                .toList();
        String next = null;
        if (hasNext) {
            AdminAuditLogRepository.AuditRow last = page.get(page.size() - 1);
            next = AdminAuditCursor.encode(jsonMapper, last.createdAt(), last.id());
        }
        return new AuditLogPage(items, next, hasNext);
    }

    @Transactional(readOnly = true)
    public OpsSummary summary() {
        Long users = jdbc.queryForObject("SELECT count(*) FROM users", Long.class);
        Map<String, Long> outbox = statusCounts("outbox_events", OUTBOX_STATUSES);
        Map<String, Long> imports = statusCounts("import_batches", IMPORT_STATUSES);
        return new OpsSummary(users == null ? 0 : users, outbox, outbox.get("DEAD"), imports, serviceMode.currentMode());
    }

    /** 상태별 건수. 0건 상태도 키를 넣는다. 테이블 이름은 이 클래스의 상수만 쓴다(사용자 입력 아님) */
    private Map<String, Long> statusCounts(String table, List<String> statuses) {
        Map<String, Long> counts = new LinkedHashMap<>();
        statuses.forEach(s -> counts.put(s, 0L));
        jdbc.query("SELECT status, count(*) AS n FROM " + table + " GROUP BY status", rs -> {
            String status = rs.getString("status");
            if (!counts.containsKey(status)) {
                throw new IllegalStateException("unexpected status in " + table);
            }
            counts.put(status, rs.getLong("n"));
        });
        return counts;
    }

    private JsonNode readDetail(String json) {
        return jsonMapper.readTree(json);
    }

    private static OffsetDateTime display(Instant i) {
        return i.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }
}
