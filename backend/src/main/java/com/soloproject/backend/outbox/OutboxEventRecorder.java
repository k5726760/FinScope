package com.soloproject.backend.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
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
 * <p>
 * {@code created_at}·{@code next_retry_at}은 앱 {@link Clock}(마이크로초 절삭, PostgreSQL TIMESTAMPTZ 정밀도)으로 넣는다
 * (P5 Q14). 선점·만료 판단도 같은 Clock으로 하므로 고정·이동 Clock 테스트에서도 바로 선점된다.
 * P5 이전에 DB {@code now()}로 들어간 행은 실제 시각과 같아서 그대로 호환된다.
 */
@Component
public class OutboxEventRecorder {

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OutboxEventRecorder(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID record(long userId, String aggregateType, long aggregateId, OutboxEventType type,
                       Map<String, ?> payload) {
        UUID eventId = UUID.randomUUID();
        Timestamp now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload,
                                           created_at, next_retry_at)
                VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?)
                """, eventId, aggregateType, aggregateId, userId, type.name(), jsonMapper.writeValueAsString(payload),
                now, now);
        return eventId;
    }
}
