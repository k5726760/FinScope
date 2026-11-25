package com.soloproject.backend.importbatch;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.soloproject.backend.ingestion.NormalizedRow;
import com.soloproject.backend.ingestion.RefundMatching;

/**
 * CSV 적재 트랜잭션 안에서 transactions에 쓰는 문장들 (SCHEMA §5). 모두 호출자의 트랜잭션에서 실행된다.
 * 건수는 JDBC batch 반환값(드라이버 설정에 따라 SUCCESS_NO_INFO = -2)에 의존하지 않고 import_id로 다시 센다.
 */
@Component
public class ImportLedgerWriter {

    static final String INSERT_SQL = """
            INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                                      amount_krw, original_amount, original_currency, tx_type, entry_kind, category,
                                      account_name, expense_type, is_excluded, exclusion_reason, row_fingerprint,
                                      created_at, updated_at)
            VALUES (?, ?, 'CSV', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, row_fingerprint) DO NOTHING
            """;

    /** 취소 행 (매칭 대상) */
    public record RefundRow(long id, Long importId, LocalDate transactedOn, String accountName,
                            String normalizedDescription, RefundMatching.Money money) {
    }

    /** 매칭된 원거래 정보 (이벤트 영향 범위) */
    public record Original(long id, String category, LocalDate transactedOn) {
    }

    /** 수동 거래 중복 의심: CSV 새 거래 id → 같은 날짜·금액·정규화 가맹점의 수동 거래 id */
    public record ManualDuplicate(long csvTransactionId, long manualTransactionId) {
    }

    private final JdbcTemplate jdbc;

    public ImportLedgerWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** ③ INSERT ... ON CONFLICT DO NOTHING을 batchSize 단위로 보낸다 (커밋 단위가 아님). 드라이버 반환값을 그대로 돌려준다 */
    public int[][] insertRows(JdbcTemplate template, long userId, long importId, List<NormalizedRow> rows,
                              Instant now, int batchSize) {
        Timestamp ts = Timestamp.from(now);
        return template.batchUpdate(INSERT_SQL, rows, batchSize, (ps, r) -> bind(ps, userId, importId, r, ts));
    }

    public int[][] insertRows(long userId, long importId, List<NormalizedRow> rows, Instant now, int batchSize) {
        return insertRows(jdbc, userId, importId, rows, now, batchSize);
    }

    /** 단건 INSERT (성능 비교용, SPEC §7). 같은 SQL을 행마다 따로 실행한다 */
    public int insertRowsOneByOne(JdbcTemplate template, long userId, long importId, List<NormalizedRow> rows,
                                  Instant now) {
        Timestamp ts = Timestamp.from(now);
        int n = 0;
        for (NormalizedRow r : rows) {
            n += template.update(INSERT_SQL, ps -> bind(ps, userId, importId, r, ts));
        }
        return n;
    }

    private static void bind(PreparedStatement ps, long userId, long importId, NormalizedRow r, Timestamp ts)
            throws SQLException {
        ps.setLong(1, userId);
        ps.setLong(2, importId);
        ps.setDate(3, Date.valueOf(r.transactedOn()));
        ps.setString(4, r.description());
        ps.setString(5, r.normalizedDescription());
        ps.setLong(6, r.amountKrw());
        ps.setBigDecimal(7, r.originalAmount());
        ps.setString(8, r.originalCurrency());
        ps.setString(9, r.txType());
        ps.setString(10, r.entryKind());
        ps.setString(11, r.category());
        ps.setString(12, r.accountName());
        if (r.expenseType() == null) {
            ps.setNull(13, Types.VARCHAR);
        } else {
            ps.setString(13, r.expenseType());
        }
        ps.setBoolean(14, r.excluded());
        ps.setString(15, r.exclusionReason());
        ps.setString(16, r.rowFingerprint());
        ps.setTimestamp(17, ts);
        ps.setTimestamp(18, ts);
    }

    /** 이 import로 실제 저장된 행 수 (같은 트랜잭션 안이므로 정확하다) */
    public int countByImport(long importId) {
        Integer n = jdbc.queryForObject("SELECT count(*)::int FROM transactions WHERE import_id = ?", Integer.class,
                importId);
        return n == null ? 0 : n;
    }

    /** 이 import로 저장된 행의 fingerprint → id */
    public Map<String, Long> idsByFingerprint(long importId) {
        Map<String, Long> m = new HashMap<>();
        jdbc.query("SELECT row_fingerprint, id FROM transactions WHERE import_id = ?",
                rs -> {
                    m.put(rs.getString(1), rs.getLong(2));
                }, importId);
        return m;
    }

    // ------------------------------------------------------------------ 환불 매칭 (SPEC §2.2 규칙 5)

    /** 사용자의 미매칭 취소 행 전부 (이번 파일 + 이전 import), 거래일·id 순. 행을 잠근다 */
    public List<RefundRow> lockUnmatchedRefunds(long userId) {
        return jdbc.query("""
                SELECT id, import_id, transacted_on, account_name, normalized_description, amount_krw,
                       original_currency, original_amount
                  FROM transactions
                 WHERE user_id = ? AND entry_kind = 'REFUND' AND exclusion_reason = 'REFUND_UNMATCHED'
                 ORDER BY transacted_on, id
                   FOR UPDATE
                """, (rs, n) -> new RefundRow(rs.getLong("id"), rs.getObject("import_id", Long.class),
                rs.getObject("transacted_on", LocalDate.class), rs.getString("account_name"),
                rs.getString("normalized_description"), new RefundMatching.Money(rs.getLong("amount_krw"),
                rs.getString("original_currency"), rs.getBigDecimal("original_amount"))), userId);
    }

    /**
     * 원거래 후보: 같은 사용자·계좌·정규화 가맹점의 CSV 일반 지출(카드대금 제외), 기간 [취소일 − 90일, 취소일]. 행을 잠근다.
     * 금액·연결 여부는 {@link RefundMatching}이 판단한다.
     */
    public List<RefundMatching.Candidate> lockCandidates(long userId, RefundRow refund) {
        return jdbc.query("""
                SELECT id, transacted_on, amount_krw, original_currency, original_amount,
                       exclusion_reason IS NOT DISTINCT FROM 'REFUND_MATCHED' AS refunded
                  FROM transactions
                 WHERE user_id = ? AND source = 'CSV' AND entry_kind = 'NORMAL' AND tx_type = 'EXPENSE'
                   AND account_name IS NOT DISTINCT FROM ? AND normalized_description = ?
                   AND transacted_on BETWEEN ? AND ?
                   AND (is_excluded = FALSE OR exclusion_reason = 'REFUND_MATCHED')
                 ORDER BY transacted_on DESC, id
                   FOR UPDATE
                """, (rs, n) -> new RefundMatching.Candidate(rs.getLong("id"),
                rs.getObject("transacted_on", LocalDate.class), new RefundMatching.Money(rs.getLong("amount_krw"),
                rs.getString("original_currency"), rs.getBigDecimal("original_amount")), rs.getBoolean("refunded")),
                userId, refund.accountName(), refund.normalizedDescription(),
                Date.valueOf(RefundMatching.windowStart(refund.transactedOn())), Date.valueOf(refund.transactedOn()));
    }

    /**
     * 매칭 성공: 취소 행 refund_of_id·REFUND_MATCHED, 원거래 집계 제외·REFUND_MATCHED·is_anomaly = false.
     * 원거래의 expense_type과 anomaly_score·anomaly_reason·anomaly_checked_at은 유지한다 (SPEC §2.2).
     */
    public Original link(long refundId, long originalId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update("""
                UPDATE transactions SET refund_of_id = ?, exclusion_reason = 'REFUND_MATCHED',
                       version = version + 1, updated_at = ?
                 WHERE id = ? AND entry_kind = 'REFUND' AND exclusion_reason = 'REFUND_UNMATCHED'
                """, originalId, ts, refundId);
        return jdbc.queryForObject("""
                UPDATE transactions SET is_excluded = TRUE, exclusion_reason = 'REFUND_MATCHED', is_anomaly = FALSE,
                       version = version + 1, updated_at = ?
                 WHERE id = ? AND is_excluded = FALSE
                RETURNING id, category, transacted_on
                """, (rs, n) -> new Original(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDate.class)),
                ts, originalId);
    }

    // ------------------------------------------------------------------ 수동 거래 중복 경고 (SPEC §2.4)

    /** 수동 거래 비교 키: 날짜·원화 금액·정규화 가맹점 (SPEC §2.4 POSSIBLE_MANUAL_DUPLICATE) */
    public record ManualKey(LocalDate transactedOn, long amountKrw, String normalizedDescription) {
    }

    /**
     * 이 import로 새로 저장된 일반 거래와 같은 날짜·금액·정규화 가맹점의 삭제되지 않은 수동 거래.
     * <p>
     * 자기 조인으로 쓰지 않는다: 같은 트랜잭션에서 방금 넣은 수만 행은 통계가 없어 플래너가 중첩 루프를 골라
     * 5만 행에서 수십 분이 걸렸다(P3 성능 측정에서 발견). 수집 기간 안의 수동 거래만 idx_tx_user_date로 읽어
     * (보통 소수의 현금 거래) 메모리에서 비교한다.
     */
    public List<ManualDuplicate> manualDuplicates(long userId, List<NormalizedRow> rows, Map<String, Long> newIds,
                                                  LocalDate periodStart, LocalDate periodEnd) {
        Map<ManualKey, List<Long>> manual = new HashMap<>();
        jdbc.query("""
                SELECT id, transacted_on, amount_krw, normalized_description FROM transactions
                 WHERE user_id = ? AND source = 'MANUAL' AND deleted_at IS NULL AND transacted_on BETWEEN ? AND ?
                 ORDER BY id
                """, rs -> {
            manual.computeIfAbsent(new ManualKey(rs.getObject(2, LocalDate.class), rs.getLong(3), rs.getString(4)),
                    k -> new java.util.ArrayList<>()).add(rs.getLong(1));
        }, userId, Date.valueOf(periodStart), Date.valueOf(periodEnd));
        List<ManualDuplicate> result = new java.util.ArrayList<>();
        if (manual.isEmpty()) {
            return result;
        }
        for (NormalizedRow r : rows) {
            Long csvId = newIds.get(r.rowFingerprint());
            if (csvId == null || r.isRefund()) {
                continue;                       // 중복으로 건너뛴 행(이번 import가 저장하지 않음)과 취소 행은 제외
            }
            for (Long manualId : manual.getOrDefault(
                    new ManualKey(r.transactedOn(), r.amountKrw(), r.normalizedDescription()), List.of())) {
                result.add(new ManualDuplicate(csvId, manualId));
            }
        }
        return result;
    }
}
