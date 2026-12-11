package com.soloproject.backend.admin;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

/**
 * 관리자 감사 기록 (V9 {@code admin_audit_logs}, SPEC §10.5 S5). 쓰기는 항상 역할 변경 등 업무 변경과 <b>같은 트랜잭션</b>에서 한다(호출자 트랜잭션에
 * 참여). {@code detail}에는 바뀐 역할·출처·요청 ID 같은 요약만 넣는다. 금액·비밀번호·토큰·JWT·이메일 원문·거래 설명은 넣지 않는다.
 * 최초 관리자 지정 명령은 Spring 없이 이 클래스를 직접 만든다(같은 SQL).
 */
@Repository
public class AdminAuditLogRepository {

    public static final String TARGET_USER = "USER";

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;

    public AdminAuditLogRepository(JdbcTemplate jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    /** @param actorUserId 보호된 명령(최초 지정)은 {@code null} */
    public void insert(Long actorUserId, AdminAuditAction action, String targetType, Long targetId, Map<String, ?> detail,
                       Instant createdAt) {
        String json = detail == null ? null : jsonMapper.writeValueAsString(detail);
        int rows = jdbc.update("""
                INSERT INTO admin_audit_logs (actor_user_id, action, target_type, target_id, detail, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                """, actorUserId, action.name(), targetType, targetId, json, Timestamp.from(createdAt));
        if (rows != 1) {
            throw new IllegalStateException("audit insert affected unexpected rows");
        }
    }

    /** 감사 기록 한 행 (detail은 저장된 JSON 문자열 그대로) */
    public record AuditRow(long id, Long actorUserId, String action, String targetType, Long targetId, String detailJson,
                           Instant createdAt) {
    }

    /** (created_at, id) 내림차순으로 최대 {@code limit}건. 커서가 있으면 그 키보다 작은 행만 */
    public List<AuditRow> list(Instant afterCreatedAt, Long afterId, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, actor_user_id, action, target_type, target_id, detail::text AS detail, created_at FROM admin_audit_logs\n");
        List<Object> args = new ArrayList<>();
        if (afterCreatedAt != null) {
            sql.append(" WHERE (created_at, id) < (?, ?)\n");
            args.add(Timestamp.from(afterCreatedAt));
            args.add(afterId);
        }
        sql.append(" ORDER BY created_at DESC, id DESC\n LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, n) -> {
            long actor = rs.getLong("actor_user_id");
            Long actorId = rs.wasNull() ? null : actor;
            long target = rs.getLong("target_id");
            Long targetId = rs.wasNull() ? null : target;
            return new AuditRow(rs.getLong("id"), actorId, rs.getString("action"), rs.getString("target_type"), targetId,
                    rs.getString("detail"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
        }, args.toArray());
    }
}
