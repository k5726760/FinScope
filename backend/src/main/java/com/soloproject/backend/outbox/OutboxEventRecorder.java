package com.soloproject.backend.outbox;

import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * 원장·프로필 변경과 <b>같은 트랜잭션</b>에서 outbox_events에 이벤트를 INSERT한다 (AGENTS §2).
 * 메시지를 직접 발행하지 않는다. 호출자의 트랜잭션이 없으면 실패한다(MANDATORY).
 * 실제 릴레이(선점·Analytics 호출·결과 저장)는 P5에서 구현한다.
 */
@Component
public class OutboxEventRecorder {

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public OutboxEventRecorder(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID record(long userId, String aggregateType, long aggregateId, OutboxEventType type,
                       Map<String, ?> payload) {
        UUID eventId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload)
                VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB))
                """, eventId, aggregateType, aggregateId, userId, type.name(), jsonMapper.writeValueAsString(payload));
        return eventId;
    }
}
