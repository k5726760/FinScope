package com.soloproject.backend.recovery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.soloproject.backend.outbox.OutboxEventType;

/**
 * {@code outbox_recoveries} SQL (P5 5-8, V5). 상태 전이는 모두 "지금 상태·attempt·활성 이벤트가 이 값일 때만" 바꾸는
 * 조건부 UPDATE이고, 호출자는 반환 건수가 1인지 확인한다. 잠금 순서(⓪ outbox 행 → ① users → ④ 이 행)는 호출자가 지킨다.
 */
@Component
public class RecoveryRepository {

    public static final String WAITING = "WAITING";
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String AWAITING = "AWAITING_FORECAST";
    public static final String COMPLETED = "COMPLETED";
    public static final String EXHAUSTED = "EXHAUSTED";
    public static final String MANUAL = "MANUAL";

    /** 한 행 (잠근 상태 또는 읽기만) */
    public record Row(UUID rootEventId, long userId, OutboxEventType rootStage, OutboxEventType currentStage,
                      UUID currentDeadEventId, UUID activeEventId, int attempt, int forecastRequests, String status,
                      Instant failedAt, String failedAtSource, Instant nextAttemptAt, String holdReason,
                      Instant rootRecoveredAt, String forecastResult, Instant awaitingSince, Long awaitLedger,
                      Long awaitAnalysis, Long awaitProfile, Instant completedAt) {
    }

    private final JdbcTemplate jdbc;

    public RecoveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLUMNS = """
            root_event_id, user_id, root_stage, current_stage, current_dead_event_id, active_event_id, attempt,
            forecast_requests, status, failed_at, failed_at_source, next_attempt_at, hold_reason, root_recovered_at,
            forecast_result, awaiting_since, await_ledger_version, await_analysis_version, await_profile_version,
            completed_at""";

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getObject(1, UUID.class), rs.getLong(2), OutboxEventType.valueOf(rs.getString(3)),
                OutboxEventType.valueOf(rs.getString(4)), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class),
                rs.getInt(7), rs.getInt(8), rs.getString(9), instant(rs, 10), rs.getString(11), instant(rs, 12),
                rs.getString(13), instant(rs, 14), rs.getString(15), instant(rs, 16), (Long) rs.getObject(17),
                (Long) rs.getObject(18), (Long) rs.getObject(19), instant(rs, 20));
    }

    private static Instant instant(ResultSet rs, int i) throws SQLException {
        OffsetDateTime v = rs.getObject(i, OffsetDateTime.class);
        return v == null ? null : v.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    // ================================================================== 읽기

    /** 잠금 순서 ④: 호출자가 ⓪·①을 잡은 뒤에만 부른다 */
    public Optional<Row> lock(UUID root) {
        return jdbc.query("SELECT " + COLUMNS + " FROM outbox_recoveries WHERE root_event_id = ? FOR UPDATE",
                RecoveryRepository::row, root).stream().findFirst();
    }

    /** 예정 시각이 된 후보 행 (잠그지 않고 읽는다. 처리 트랜잭션이 잠금 뒤 다시 확인한다) */
    public List<Row> dueRows(String status, Instant now, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM outbox_recoveries"
                + " WHERE status = ? AND next_attempt_at <= ? ORDER BY next_attempt_at, root_event_id LIMIT ?",
                RecoveryRepository::row, status, ts(now), limit);
    }

    /**
     * 항목 트랜잭션이 국소 오류로 롤백된 WAITING·AWAITING 행의 예정 시각만 미룬다 (P5 최종 보완 A). 후보를 읽었을 때({@code seen})와
     * 상태·단계·attempt·확인 요청 수·실패·활성 이벤트·AWAITING 기준·예정 시각이 모두 같고 새 시각이 더 늦을 때만 바꾼다.
     * attempt·forecast_requests·hold_reason·상태는 바꾸지 않는다. 호출자가 ① users를 먼저 잠근다.
     *
     * @return 바뀐 행 수 (0이면 그사이 다른 작업자가 상태나 예정 시각을 바꿨다)
     */
    public int deferAfterFailure(Row seen, Instant next, Instant now) {
        if (!WAITING.equals(seen.status()) && !AWAITING.equals(seen.status())) {
            return 0;
        }
        return jdbc.update("""
                UPDATE outbox_recoveries SET next_attempt_at = ?, updated_at = ?
                 WHERE root_event_id = ? AND user_id = ? AND status = ? AND status IN ('WAITING', 'AWAITING_FORECAST')
                   AND current_stage = ? AND attempt = ? AND forecast_requests = ?
                   AND current_dead_event_id IS NOT DISTINCT FROM ?::uuid
                   AND active_event_id IS NOT DISTINCT FROM ?::uuid
                   AND awaiting_since IS NOT DISTINCT FROM ?::timestamptz
                   AND await_ledger_version IS NOT DISTINCT FROM ?::bigint
                   AND await_analysis_version IS NOT DISTINCT FROM ?::bigint
                   AND await_profile_version IS NOT DISTINCT FROM ?::bigint
                   AND next_attempt_at = ? AND next_attempt_at < ?""",
                ts(next), ts(now), seen.rootEventId(), seen.userId(), seen.status(), seen.currentStage().name(),
                seen.attempt(), seen.forecastRequests(), seen.currentDeadEventId(), seen.activeEventId(),
                ts(seen.awaitingSince()), seen.awaitLedger(), seen.awaitAnalysis(), seen.awaitProfile(),
                ts(seen.nextAttemptAt()), ts(next));
    }

    public Optional<Row> find(UUID root) {
        return jdbc.query("SELECT " + COLUMNS + " FROM outbox_recoveries WHERE root_event_id = ?", RecoveryRepository::row,
                root).stream().findFirst();
    }

    public List<Row> forUser(long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM outbox_recoveries WHERE user_id = ? ORDER BY created_at",
                RecoveryRepository::row, userId);
    }

    /** 처리할 차례인 WAITING·AWAITING 행 (잠그지 않음, 후보만) */
    public List<UUID> due(String status, Instant now, int limit) {
        return jdbc.query("""
                SELECT root_event_id FROM outbox_recoveries
                 WHERE status = ? AND next_attempt_at <= ? ORDER BY next_attempt_at, root_event_id LIMIT ?""",
                (rs, n) -> rs.getObject(1, UUID.class), status, ts(now), limit);
    }

    // ================================================================== 생성 (발견)

    /** @return 1 = 새 행, 0 = 이미 있음 */
    public int insertWaiting(UUID root, long userId, OutboxEventType stage, Instant failedAt, String source,
                             Instant next, Instant now) {
        return jdbc.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    status, failed_at, failed_at_source, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'WAITING', ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""",
                root, userId, stage.name(), stage.name(), root, ts(failedAt), source, ts(next), ts(now), ts(now));
    }

    public int insertManual(UUID root, long userId, OutboxEventType stage, Instant failedAt, String source,
                            String reason, Instant now) {
        return jdbc.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    status, failed_at, failed_at_source, hold_reason, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'MANUAL', ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""",
                root, userId, stage.name(), stage.name(), root, ts(failedAt), source, reason, ts(now), ts(now));
    }

    // ================================================================== 상태 전이 (조건부)

    /** IN_PROGRESS 체인의 활성 이벤트가 DEAD → WAITING(다음 시도) */
    public int chainFailedWaiting(UUID root, UUID dead, OutboxEventType stage, Instant next, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'WAITING', current_dead_event_id = ?, current_stage = ?,
                       active_event_id = NULL, next_attempt_at = ?, updated_at = ?
                 WHERE root_event_id = ? AND status = 'IN_PROGRESS' AND active_event_id = ?""",
                dead, stage.name(), ts(next), ts(now), root, dead);
    }

    /** IN_PROGRESS 체인의 활성 이벤트가 DEAD → MANUAL 또는 EXHAUSTED */
    public int chainFailedTerminal(UUID root, UUID dead, OutboxEventType stage, String status, String reason,
                                   Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = ?, current_dead_event_id = ?, current_stage = ?,
                       active_event_id = NULL, next_attempt_at = NULL, hold_reason = ?, updated_at = ?
                 WHERE root_event_id = ? AND status = 'IN_PROGRESS' AND active_event_id = ?""",
                status, dead, stage.name(), reason, ts(now), root, dead);
    }

    /** WAITING → IN_PROGRESS (attempt + 1). 복구 이벤트 INSERT와 같은 트랜잭션 */
    public int start(UUID root, int expectedAttempt, UUID active, OutboxEventType stage, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'IN_PROGRESS', attempt = attempt + 1, active_event_id = ?,
                       current_stage = ?, next_attempt_at = NULL, updated_at = ?
                 WHERE root_event_id = ? AND status = 'WAITING' AND attempt = ?""",
                active, stage.name(), ts(now), root, expectedAttempt);
    }

    /** HOLD: attempt는 그대로 두고 다음 확인 시각만 미룬다 */
    public int postpone(UUID root, String status, Instant next, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET next_attempt_at = ?, updated_at = ?
                 WHERE root_event_id = ? AND status = ?""", ts(next), ts(now), root, status);
    }

    public int toManual(UUID root, String fromStatus, String reason, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'MANUAL', next_attempt_at = NULL, active_event_id = NULL,
                       hold_reason = ?, awaiting_since = NULL, await_ledger_version = NULL,
                       await_analysis_version = NULL, await_profile_version = NULL, updated_at = ?
                 WHERE root_event_id = ? AND status = ?""", reason, ts(now), root, fromStatus);
    }

    /** 체인의 다음 단계·재예약: 활성 이벤트를 새 이벤트로 (relay 저장 트랜잭션) */
    public int advance(UUID root, UUID expectedActive, UUID nextActive, OutboxEventType stage, Instant rootRecoveredAt,
                       Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET active_event_id = ?, current_stage = ?,
                       root_recovered_at = COALESCE(root_recovered_at, ?), updated_at = ?
                 WHERE root_event_id = ? AND status = 'IN_PROGRESS' AND active_event_id = ?""",
                nextActive, stage.name(), ts(rootRecoveredAt), ts(now), root, expectedActive);
    }

    /** IN_PROGRESS → COMPLETED (relay 저장 트랜잭션) */
    public int completeFromActive(UUID root, UUID expectedActive, String result, Instant rootRecoveredAt, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'COMPLETED', forecast_result = ?, active_event_id = NULL,
                       root_recovered_at = COALESCE(root_recovered_at, ?), completed_at = ?, hold_reason = NULL,
                       updated_at = ?
                 WHERE root_event_id = ? AND status = 'IN_PROGRESS' AND active_event_id = ?""",
                result, ts(rootRecoveredAt), ts(now), ts(now), root, expectedActive);
    }

    /** IN_PROGRESS → AWAITING_FORECAST (relay 저장 트랜잭션): 그때의 세 버전을 근거 기준으로 남긴다 */
    public int awaitFromActive(UUID root, UUID expectedActive, long ledger, long analysis, long profile, Instant next,
                               Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'AWAITING_FORECAST', active_event_id = NULL,
                       current_stage = 'ForecastRequested', awaiting_since = ?, await_ledger_version = ?,
                       await_analysis_version = ?, await_profile_version = ?, next_attempt_at = ?, updated_at = ?
                 WHERE root_event_id = ? AND status = 'IN_PROGRESS' AND active_event_id = ?""",
                ts(now), ledger, analysis, profile, ts(next), ts(now), root, expectedActive);
    }

    /** AWAITING → COMPLETED (근거 확인 또는 선행 조건 미충족) */
    public int completeFromAwaiting(UUID root, String result, Instant rootRecoveredAt, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'COMPLETED', forecast_result = ?, next_attempt_at = NULL,
                       root_recovered_at = COALESCE(root_recovered_at, ?), completed_at = ?, awaiting_since = NULL,
                       await_ledger_version = NULL, await_analysis_version = NULL, await_profile_version = NULL,
                       updated_at = ?
                 WHERE root_event_id = ? AND status = 'AWAITING_FORECAST'""",
                result, ts(rootRecoveredAt), ts(now), ts(now), root);
    }

    /** AWAITING → IN_PROGRESS: 확인용 후속 FORECAST (attempt는 그대로, forecast_requests + 1) */
    public int followUp(UUID root, int expectedRequests, UUID active, Instant now) {
        return jdbc.update("""
                UPDATE outbox_recoveries SET status = 'IN_PROGRESS', forecast_requests = forecast_requests + 1,
                       active_event_id = ?, next_attempt_at = NULL, awaiting_since = NULL, await_ledger_version = NULL,
                       await_analysis_version = NULL, await_profile_version = NULL, updated_at = ?
                 WHERE root_event_id = ? AND status = 'AWAITING_FORECAST' AND forecast_requests = ?""",
                active, ts(now), root, expectedRequests);
    }
}
