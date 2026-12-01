package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 폴백 입력 읽기 (P5 5-7). 읽기 전용이며 {@link ForecastProvider}가 연 읽기 전용 REPEATABLE READ 트랜잭션 안에서만 부른다.
 * 쓰기·잠금이 없다. 모든 쿼리는 {@code user_id} 조건을 포함한다(AGENTS §5).
 */
@Component
public class ForecastFallbackReader {

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;

    public ForecastFallbackReader(JdbcTemplate jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 요청 대상 월과 정확히 1개월 전 대상 월의 스냅샷 (최대 2행). {@code uq_snapshot_user_month (user_id, target_month)}로 찾는다.
     * 손상된 JSON은 null 일정으로 넘겨 선택기가 그 행만 제외한다(원본을 로그에 남기지 않음).
     */
    public List<SnapshotSelector.Candidate> snapshots(long userId, YearMonth requested) {
        return jdbc.query("""
                SELECT id, target_month, as_of_date, ledger_version, analysis_version, profile_version,
                       fixed_monthly_total, variable_daily_average, predicted_monthly_expense, fixed_schedule::text,
                       anomaly_total, basis_months, observed_days, low_confidence, analytics_version, generated_at,
                       long_term_monthly_expense, coverage_ratio
                  FROM monthly_pattern_snapshots
                 WHERE user_id = ? AND target_month IN (?, ?)
                 ORDER BY target_month DESC""", this::candidate, userId,
                Date.valueOf(requested.atDay(1)), Date.valueOf(requested.minusMonths(1).atDay(1)));
    }

    private SnapshotSelector.Candidate candidate(ResultSet rs, int n) throws SQLException {
        Timestamp generated = rs.getTimestamp(16);
        return new SnapshotSelector.Candidate(rs.getLong(1), rs.getObject(2, LocalDate.class),
                rs.getObject(3, LocalDate.class), rs.getLong(4), rs.getLong(5), rs.getLong(6), nullableLong(rs, 7),
                rs.getBigDecimal(8), nullableLong(rs, 9), json(rs.getString(10)), nullableLong(rs, 11),
                nullableInt(rs, 12), nullableInt(rs, 13), nullableBoolean(rs, 14), rs.getString(15),
                generated == null ? null : generated.toInstant(), nullableLong(rs, 17), rs.getBigDecimal(18));
    }

    private JsonNode json(String s) {
        if (s == null) {
            return null;
        }
        try {
            return jsonMapper.readTree(s);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static Long nullableLong(ResultSet rs, int i) throws SQLException {
        long v = rs.getLong(i);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, int i) throws SQLException {
        int v = rs.getInt(i);
        return rs.wasNull() ? null : v;
    }

    private static Boolean nullableBoolean(ResultSet rs, int i) throws SQLException {
        boolean v = rs.getBoolean(i);
        return rs.wasNull() ? null : v;
    }

    /** SIMPLE_AVERAGE 합계: T(이상 지출 제외)와 A(이상 지출). PostgreSQL {@code sum(bigint)}은 numeric이라 넘치지 않는다 */
    record Totals(BigInteger averaged, BigInteger anomaly) {
    }

    /**
     * 기준 기간 적격 지출 합계 한 번의 집계 (거래를 메모리에 올리지 않음). 적격 조건은 정식 예측 입력과 같다
     * ({@link ForecastInputReader#ELIGIBLE}: 지출·일반 거래·집계 포함·삭제 안 됨·FIXED/VARIABLE/UNCLASSIFIED).
     */
    Totals totals(long userId, LocalDate basisStart, LocalDate basisEnd) {
        return jdbc.queryForObject("SELECT COALESCE(sum(t.amount_krw) FILTER (WHERE NOT t.is_anomaly), 0), "
                + "COALESCE(sum(t.amount_krw) FILTER (WHERE t.is_anomaly), 0) FROM transactions t WHERE t.user_id = ? AND "
                + ForecastInputReader.ELIGIBLE + " AND t.transacted_on BETWEEN ? AND ?",
                (rs, n) -> new Totals(exact(rs.getBigDecimal(1)), exact(rs.getBigDecimal(2))), userId,
                Date.valueOf(basisStart), Date.valueOf(basisEnd));
    }

    private static BigInteger exact(BigDecimal d) {
        return d.toBigIntegerExact();
    }
}
