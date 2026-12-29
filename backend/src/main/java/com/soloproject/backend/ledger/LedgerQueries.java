package com.soloproject.backend.ledger;

import java.sql.Date;
import java.time.LocalDate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 원장 집계 쿼리 (SCHEMA §3, §5). 예측(P5·P6)에서 쓰고, P2에서는 삭제된 수동 거래가 빠지는지 검증한다.
 */
@Component
public class LedgerQueries {

    private final JdbcTemplate jdbcTemplate;

    public LedgerQueries(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 관측 일수 = |기준 기간 ∩ (완료 import 수집 기간 ∪ 삭제되지 않은 수동 거래일)| (SPEC §3.B, SCHEMA §3).
     * 수집 기간이 겹쳐도 날짜는 한 번만 센다.
     * 기준 기간 밖의 수동 거래일은 교집합에 남지 않으므로 처음부터 읽지 않는다.
     */
    public int observedDays(long userId, LocalDate basisStart, LocalDate basisEnd) {
        Date start = Date.valueOf(basisStart);
        Date end = Date.valueOf(basisEnd);
        Integer days = jdbcTemplate.queryForObject("""
                WITH coverage AS (
                  SELECT range_agg(r) AS m
                    FROM (SELECT daterange(period_start, period_end, '[]') AS r
                            FROM import_batches WHERE user_id = ? AND status = 'COMPLETED'
                          UNION ALL
                          SELECT daterange(transacted_on, transacted_on, '[]')
                            FROM transactions WHERE user_id = ? AND source = 'MANUAL' AND deleted_at IS NULL
                             AND transacted_on BETWEEN ? AND ?) x
                )
                SELECT COALESCE(sum(upper(r) - lower(r)), 0)::int AS observed_days
                  FROM coverage, unnest(coverage.m * datemultirange(daterange(?, ?, '[]'))) AS r
                """, Integer.class, userId, userId, start, end, start, end);
        return days == null ? 0 : days;
    }

    /**
     * 새 import의 수집 기간이 기존 수집 기간(완료 import ∪ 삭제되지 않은 수동 거래일)에 다 들어가지 않는가 (SCHEMA §3, SPEC §3.0).
     * 새 import를 COMPLETED로 바꾸기 <b>전에</b> 부른다. 기존 수집 기간이 없으면 true.
     */
    public boolean coverageExpandedBy(long userId, LocalDate periodStart, LocalDate periodEnd) {
        Boolean expanded = jdbcTemplate.queryForObject("""
                WITH coverage AS (
                  SELECT range_agg(r) AS m
                    FROM (SELECT daterange(period_start, period_end, '[]') AS r
                            FROM import_batches WHERE user_id = ? AND status = 'COMPLETED'
                          UNION ALL
                          SELECT daterange(transacted_on, transacted_on, '[]')
                            FROM transactions WHERE user_id = ? AND source = 'MANUAL' AND deleted_at IS NULL) x
                )
                SELECT COALESCE(NOT (coverage.m @> daterange(?, ?, '[]')), TRUE) FROM coverage
                """, Boolean.class, userId, userId, Date.valueOf(periodStart), Date.valueOf(periodEnd));
        return expanded == null || expanded;
    }

    /** 집계 대상 지출 합계 (일반 지출, 집계 제외·이상 지출 제외): idx_tx_user_expense_active 조건과 같다 */
    public long activeExpenseTotal(long userId, LocalDate from, LocalDate to) {
        Long total = jdbcTemplate.queryForObject("""
                SELECT COALESCE(sum(amount_krw), 0) FROM transactions
                 WHERE user_id = ? AND tx_type = 'EXPENSE' AND entry_kind = 'NORMAL'
                   AND is_excluded = FALSE AND is_anomaly = FALSE AND transacted_on BETWEEN ? AND ?
                """, Long.class, userId, Date.valueOf(from), Date.valueOf(to));
        return total == null ? 0 : total;
    }
}
