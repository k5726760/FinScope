package com.soloproject.backend.alert;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 알림 조회·읽음 SQL (SCHEMA §9, API §6, P6-5). 모든 문장에 인증 사용자 {@code user_id} 조건이 있다 (AGENTS §5).
 * <ul>
 *   <li>목록: 한 문장으로 알림과 연결 거래의 삭제·취소 매칭 여부를 함께 읽는다(알림별 추가 조회 없음, WU-D도 같은 JOIN에 열만 추가).
 *       연결 거래 JOIN에도 같은 사용자 조건을 둬 다른 사용자의 거래 상태가 섞이지 않게 한다.</li>
 *   <li>정렬·커서는 {@code (created_at, id)} 내림차순. 기존 인덱스 {@code idx_alerts_user_created}·
 *       {@code idx_alerts_unread}(부분 인덱스, {@code is_read = FALSE})와 같은 순서다. 실제 실행 계획은 P6-6에서 확인한다.</li>
 *   <li>읽음: {@code UPDATE ... WHERE id AND user_id}. 이미 읽은 알림도 조건에 맞으면 1건으로 센다(멱등 204).</li>
 * </ul>
 */
@Repository
public class AlertRepository {

    /**
     * 저장 행 그대로 (payload는 JSON 문자열, 거래 연결 상태는 JOIN 결과). {@code linkedTransactionRefunded}는 같은 사용자의 연결 거래
     * {@code exclusion_reason = 'REFUND_MATCHED'}(2026-12-03 P6-7d 개선 WU-D, 현재 상태 표시용). 연결 거래가 없으면 둘 다 false.
     */
    public record AlertRow(long id, String alertType, LocalDate alertDate, String message, Long transactionId,
                           String payloadJson, boolean read, Instant createdAt, boolean linkedTransactionFound,
                           boolean linkedTransactionDeleted, boolean linkedTransactionRefunded) {
    }

    private static final String SELECT = """
            SELECT a.id, a.alert_type, a.alert_date, a.message, a.transaction_id, a.payload::text AS payload_json,
                   a.is_read, a.created_at, t.id AS linked_tx_id, (t.deleted_at IS NOT NULL) AS linked_tx_deleted,
                   (t.exclusion_reason IS NOT DISTINCT FROM 'REFUND_MATCHED') AS linked_tx_refunded
              FROM alerts a
              LEFT JOIN transactions t ON t.id = a.transaction_id AND t.user_id = ?
             WHERE a.user_id = ?
            """;

    private static final RowMapper<AlertRow> ROW = AlertRepository::row;

    private final JdbcTemplate jdbc;

    public AlertRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 사용자의 알림을 (created_at, id) 내림차순으로 최대 {@code limit}건. 커서가 있으면 그 키보다 작은 행만 */
    public List<AlertRow> listOwned(long userId, boolean unreadOnly, Instant afterCreatedAt, Long afterId, int limit) {
        StringBuilder sql = new StringBuilder(SELECT);
        List<Object> args = new ArrayList<>(List.of(userId, userId));
        if (unreadOnly) {
            sql.append("   AND a.is_read = FALSE\n");
        }
        if (afterCreatedAt != null) {
            sql.append("   AND (a.created_at, a.id) < (?, ?)\n");
            args.add(Timestamp.from(afterCreatedAt));
            args.add(afterId);
        }
        sql.append(" ORDER BY a.created_at DESC, a.id DESC\n LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), ROW, args.toArray());
    }

    /** @return 조건에 맞은 행 수 (0 = 없는 알림 또는 다른 사용자의 알림) */
    public int markRead(long userId, long alertId) {
        return jdbc.update("UPDATE alerts SET is_read = TRUE WHERE id = ? AND user_id = ?", alertId, userId);
    }

    private static AlertRow row(ResultSet rs, int n) throws SQLException {
        long txId = rs.getLong("transaction_id");
        Long transactionId = rs.wasNull() ? null : txId;
        rs.getLong("linked_tx_id");
        boolean found = !rs.wasNull();
        OffsetDateTime created = rs.getObject("created_at", OffsetDateTime.class);
        return new AlertRow(rs.getLong("id"), rs.getString("alert_type"), rs.getObject("alert_date", LocalDate.class),
                rs.getString("message"), transactionId, rs.getString("payload_json"), rs.getBoolean("is_read"),
                created.toInstant(), found, found && rs.getBoolean("linked_tx_deleted"),
                found && rs.getBoolean("linked_tx_refunded"));
    }
}
