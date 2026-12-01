package com.soloproject.backend.outbox;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 내부 모니터링 (P5 5-3, Q4). 외부 API·관리자 화면은 없고(후속 단계) 페이로드는 내보내지 않는다.
 * DEAD는 저장된 {@code last_error}의 코드로 자동 복구 가능 여부를 나눈다 (복구 실행은 5-8).
 */
@Component
public class OutboxMonitor {

    public record Snapshot(Map<String, Long> countsByStatus, long expiredProcessing, long circuitOpenPending,
                           Duration oldestUnprocessedAge, Map<String, Long> deadByCode, long deadAutoRecoverable,
                           long deadNotRecoverable) {
    }

    /** 페이로드 없는 DEAD 요약 */
    public record DeadEvent(long id, UUID eventId, long userId, String eventType, String errorCode,
                            boolean autoRecoverable, int retryCount, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final OutboxRepository repository;

    public OutboxMonitor(JdbcTemplate jdbc, OutboxRepository repository) {
        this.jdbc = jdbc;
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public Snapshot snapshot() {
        Timestamp now = Timestamp.from(repository.now());
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String s : List.of("PENDING", "PROCESSING", "PUBLISHED", "DEAD")) {
            byStatus.put(s, 0L);
        }
        jdbc.query("SELECT status, count(*) FROM outbox_events GROUP BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); });
        Long expired = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE status = 'PROCESSING' AND locked_until <= ?", Long.class, now);
        Long circuit = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE status = 'PENDING' AND last_error = ?", Long.class,
                OutboxErrorCode.CIRCUIT_OPEN.name());
        OffsetDateTime oldest = jdbc.queryForObject(
                "SELECT min(created_at) FROM outbox_events WHERE status IN ('PENDING', 'PROCESSING')",
                OffsetDateTime.class);
        Map<String, Long> deadByCode = new LinkedHashMap<>();
        jdbc.query("""
                SELECT split_part(COALESCE(last_error, ''), ':', 1) AS code, count(*) FROM outbox_events
                 WHERE status = 'DEAD' GROUP BY 1 ORDER BY 1
                """, rs -> { deadByCode.put(rs.getString(1), rs.getLong(2)); });
        long auto = 0;
        long manual = 0;
        for (Map.Entry<String, Long> e : deadByCode.entrySet()) {
            boolean recoverable = OutboxErrorCode.fromStored(e.getKey()).map(OutboxErrorCode::autoRecoverable)
                    .orElse(false);
            if (recoverable) {
                auto += e.getValue();
            } else {
                manual += e.getValue();
            }
        }
        Duration age = oldest == null ? null : Duration.between(oldest.toInstant(), now.toInstant());
        return new Snapshot(byStatus, expired == null ? 0 : expired, circuit == null ? 0 : circuit, age, deadByCode,
                auto, manual);
    }

    /**
     * 자동 복구 상태 요약 (P5 5-8 N2). 상태별 건수, MANUAL·EXHAUSTED 사유별 건수, 아직 복구 행에 연결되지 않은 DEAD 수.
     * 관리 API·화면은 없고 수동 복구 기능도 없다(운영 로그·이 요약으로 확인만 한다).
     */
    public record RecoverySummary(Map<String, Long> byStatus, Map<String, Long> holdReasons, long unlinkedDead) {
    }

    @Transactional(readOnly = true)
    public RecoverySummary recoverySummary() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String s : List.of("WAITING", "IN_PROGRESS", "AWAITING_FORECAST", "COMPLETED", "EXHAUSTED", "MANUAL")) {
            byStatus.put(s, 0L);
        }
        jdbc.query("SELECT status, count(*) FROM outbox_recoveries GROUP BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); });
        Map<String, Long> reasons = new LinkedHashMap<>();
        jdbc.query("""
                SELECT hold_reason, count(*) FROM outbox_recoveries WHERE status IN ('MANUAL', 'EXHAUSTED')
                 GROUP BY hold_reason ORDER BY 1""", rs -> { reasons.put(rs.getString(1), rs.getLong(2)); });
        Long unlinked = jdbc.queryForObject("SELECT count(*) FROM outbox_events d WHERE "
                + com.soloproject.backend.recovery.AnalysisIntegrityReader.UNLINKED_DEAD, Long.class);
        return new RecoverySummary(byStatus, reasons, unlinked == null ? 0 : unlinked);
    }

    /** DEAD 이벤트 (오래된 순, 최대 limit건). 감사 이력이라 지우지 않는다 */
    @Transactional(readOnly = true)
    public List<DeadEvent> deadEvents(int limit) {
        return jdbc.query("""
                SELECT id, event_id, user_id, event_type, last_error, retry_count, created_at
                  FROM outbox_events WHERE status = 'DEAD' ORDER BY id LIMIT ?
                """, (rs, n) -> {
            String code = OutboxErrorCode.fromStored(rs.getString("last_error")).map(Enum::name).orElse("UNKNOWN");
            boolean auto = OutboxErrorCode.fromStored(rs.getString("last_error"))
                    .map(OutboxErrorCode::autoRecoverable).orElse(false);
            return new DeadEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class), rs.getLong("user_id"),
                    rs.getString("event_type"), code, auto, rs.getInt("retry_count"),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant());
        }, limit);
    }
}
