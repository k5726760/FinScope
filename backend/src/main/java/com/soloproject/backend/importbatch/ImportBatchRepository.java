package com.soloproject.backend.importbatch;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * import_batches 접근 (SCHEMA §3). JPA 엔티티를 두지 않고 네이티브 SQL만 쓴다:
 * 선점 토큰 확인·잠금 순서를 문장 단위로 통제하기 위해서다 (AGENTS §2, JPA flush 순서 문제 회피).
 * 현재 시각은 앱 Clock 값을 파라미터로 받는다(DB now()를 쓰지 않음, 선점 만료 테스트 재현성).
 */
@Repository
public class ImportBatchRepository {

    /** 선점된 import (워커 입력) */
    public record Claimed(long id, long userId, String sourceType, String filePath, int attemptCount,
                          BigDecimal exchangeRate, Instant createdAt, UUID token) {
    }

    /** 조회용 한 행 */
    public record ImportRow(long id, long userId, String sourceType, String originalFilename, String status,
                            BigDecimal exchangeRate, Integer totalRows, int insertedCount, int skippedDuplicateCount,
                            int failedCount, String failedRowsJson, String warningsJson, LocalDate periodStart,
                            LocalDate periodEnd, String errorMessage, Instant createdAt, Instant completedAt) {
    }

    /** 파일 정리용: 파일을 가리키는 import의 상태 */
    public record FileOwner(String status, Instant completedAt) {
    }

    private static final String COLUMNS = """
            id, user_id, source_type, original_filename, status, exchange_rate, total_rows, inserted_count,
            skipped_duplicate_count, failed_count, failed_rows::text AS failed_rows, warnings::text AS warnings,
            period_start, period_end, error_message, created_at, completed_at""";

    private static final RowMapper<ImportRow> ROW = (rs, n) -> new ImportRow(rs.getLong("id"), rs.getLong("user_id"),
            rs.getString("source_type"), rs.getString("original_filename"), rs.getString("status"),
            rs.getBigDecimal("exchange_rate"), (Integer) rs.getObject("total_rows"), rs.getInt("inserted_count"),
            rs.getInt("skipped_duplicate_count"), rs.getInt("failed_count"), rs.getString("failed_rows"),
            rs.getString("warnings"), localDate(rs, "period_start"), localDate(rs, "period_end"),
            rs.getString("error_message"), instant(rs, "created_at"), instant(rs, "completed_at"));

    private final JdbcTemplate jdbc;

    public ImportBatchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ 접수

    /** ④ PENDING으로 접수. uq_import_in_progress 위반이면 DataIntegrityViolationException */
    public long insertPending(long userId, String sourceType, String originalFilename, String fileSha256,
                              BigDecimal exchangeRate, String filePath, Instant createdAt) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, exchange_rate,
                                                file_path, status, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?)
                    """, new String[] {"id"});
            ps.setLong(1, userId);
            ps.setString(2, sourceType);
            ps.setString(3, originalFilename);
            ps.setString(4, fileSha256);
            ps.setBigDecimal(5, exchangeRate);
            ps.setString(6, filePath);
            ps.setTimestamp(7, Timestamp.from(createdAt));
            return ps;
        }, keys);
        return keys.getKeyAs(Long.class);
    }

    public Optional<Long> findCompletedBySha(long userId, String fileSha256) {
        return jdbc.query("""
                SELECT id FROM import_batches WHERE user_id = ? AND file_sha256 = ? AND status = 'COMPLETED'
                """, (rs, n) -> rs.getLong(1), userId, fileSha256).stream().findFirst();
    }

    // ------------------------------------------------------------------ 선점·완료 (SCHEMA §3 워커 선점 쿼리)

    /** ② 선점: PENDING이거나 선점이 만료된 PROCESSING 하나를 PROCESSING + 새 토큰으로 바꾼다. 호출자가 바로 커밋한다. */
    public Optional<Claimed> claimNext(Instant now, Duration lease) {
        UUID token = UUID.randomUUID();
        Timestamp ts = Timestamp.from(now);
        return jdbc.query("""
                UPDATE import_batches
                   SET status = 'PROCESSING', claim_token = ?, locked_until = ?,
                       attempt_count = attempt_count + 1, started_at = ?
                 WHERE id = (SELECT id FROM import_batches
                              WHERE status = 'PENDING' OR (status = 'PROCESSING' AND locked_until < ?)
                              ORDER BY created_at, id
                              LIMIT 1
                              FOR UPDATE SKIP LOCKED)
                RETURNING id, user_id, source_type, file_path, attempt_count, exchange_rate, created_at
                """, (rs, n) -> new Claimed(rs.getLong("id"), rs.getLong("user_id"), rs.getString("source_type"),
                rs.getString("file_path"), rs.getInt("attempt_count"), rs.getBigDecimal("exchange_rate"),
                instant(rs, "created_at"), token), token, Timestamp.from(now.plus(lease)), ts, ts)
                .stream().findFirst();
    }

    /** ⓪ 적재 트랜잭션 첫 문장: 행을 FOR UPDATE로 잠그고, 아직 이 토큰으로 처리 중인지 확인한다 */
    public boolean lockAndVerifyClaim(long id, UUID token) {
        List<Boolean> r = jdbc.query("""
                SELECT status = 'PROCESSING' AND claim_token = ? FROM import_batches WHERE id = ? FOR UPDATE
                """, (rs, n) -> rs.getBoolean(1), token, id);
        return !r.isEmpty() && r.getFirst();
    }

    /** 실패 확정 (토큰 확인). 0이면 선점을 잃은 것이다 */
    public int markFailed(long id, UUID token, Instant now, Integer totalRows, int failedCount, String failedRowsJson,
                          String errorMessage) {
        return jdbc.update("""
                UPDATE import_batches
                   SET status = 'FAILED', claim_token = NULL, locked_until = NULL, completed_at = ?,
                       total_rows = ?, failed_count = ?, failed_rows = CAST(? AS JSONB), error_message = ?
                 WHERE id = ? AND claim_token = ?
                """, Timestamp.from(now), totalRows, failedCount, failedRowsJson, errorMessage, id, token);
    }

    /** ④ 완료 (토큰 확인). 0이면 선점을 잃은 것이므로 호출자가 전체를 롤백한다 */
    public int markCompleted(long id, UUID token, Instant now, int totalRows, int insertedCount, int skippedCount,
                             int failedCount, String failedRowsJson, LocalDate periodStart, LocalDate periodEnd,
                             String warningsJson) {
        return jdbc.update("""
                UPDATE import_batches
                   SET status = 'COMPLETED', claim_token = NULL, locked_until = NULL, completed_at = ?,
                       total_rows = ?, inserted_count = ?, skipped_duplicate_count = ?, failed_count = ?,
                       failed_rows = CAST(? AS JSONB), period_start = ?, period_end = ?,
                       warnings = CAST(? AS JSONB), error_message = NULL
                 WHERE id = ? AND claim_token = ?
                """, Timestamp.from(now), totalRows, insertedCount, skippedCount, failedCount, failedRowsJson,
                Date.valueOf(periodStart), Date.valueOf(periodEnd), warningsJson, id, token);
    }

    // ------------------------------------------------------------------ 경고 (다른 import의 재매칭 반영)

    /** ④ 다른 import의 경고를 고치기 전에 그 행을 잠그고 읽는다 */
    public Optional<String> lockWarnings(long importId) {
        return jdbc.query("SELECT warnings::text FROM import_batches WHERE id = ? FOR UPDATE",
                (rs, n) -> Optional.ofNullable(rs.getString(1)), importId).stream().findFirst().flatMap(o -> o);
    }

    public void updateWarnings(long importId, String warningsJson) {
        jdbc.update("UPDATE import_batches SET warnings = CAST(? AS JSONB) WHERE id = ?", warningsJson, importId);
    }

    // ------------------------------------------------------------------ 조회 (소유권 조건 포함, AGENTS §5)

    public Optional<ImportRow> findOwned(long id, long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM import_batches WHERE id = ? AND user_id = ?", ROW, id, userId)
                .stream().findFirst();
    }

    /** 커서 조회: (created_at, id) 내림차순 (idx_import_user_created) */
    public List<ImportRow> listOwned(long userId, Instant afterCreatedAt, Long afterId, int limit) {
        if (afterCreatedAt == null) {
            return jdbc.query("SELECT " + COLUMNS + " FROM import_batches WHERE user_id = ? "
                    + "ORDER BY created_at DESC, id DESC LIMIT ?", ROW, userId, limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM import_batches WHERE user_id = ? AND (created_at, id) < (?, ?) "
                + "ORDER BY created_at DESC, id DESC LIMIT ?", ROW, userId, Timestamp.from(afterCreatedAt), afterId, limit);
    }

    // ------------------------------------------------------------------ 파일 정리

    /** 여러 파일의 소유 import (P5 5-8 정리 배치, 한 번에 조회). 같은 파일을 가리키는 행이 여럿이면 모두 돌려준다 */
    public java.util.Map<String, List<FileOwner>> findFileOwners(java.util.Collection<String> filePaths) {
        java.util.Map<String, List<FileOwner>> out = new java.util.HashMap<>();
        if (filePaths.isEmpty()) {
            return out;
        }
        jdbc.query(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(
                    "SELECT file_path, status, completed_at FROM import_batches WHERE file_path = ANY(?)");
            ps.setArray(1, con.createArrayOf("varchar", filePaths.toArray()));
            return ps;
        }, rs -> {
            out.computeIfAbsent(rs.getString(1), k -> new java.util.ArrayList<>())
                    .add(new FileOwner(rs.getString(2), instant(rs, "completed_at")));
        });
        return out;
    }

    public Optional<FileOwner> findFileOwner(String filePath) {
        return jdbc.query("SELECT status, completed_at FROM import_batches WHERE file_path = ?",
                (rs, n) -> new FileOwner(rs.getString(1), instant(rs, "completed_at")), filePath).stream().findFirst();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime v = rs.getObject(column, OffsetDateTime.class);
        return v == null ? null : v.toInstant();
    }

    private static LocalDate localDate(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDate.class);
    }
}
