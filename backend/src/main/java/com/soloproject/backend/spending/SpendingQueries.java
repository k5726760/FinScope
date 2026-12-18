package com.soloproject.backend.spending;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 소비 집계 SQL (SPEC §3.G). 조회 전용이고 모든 문장에 {@code user_id} 조건을 건다(AGENTS §5). 호출자의 읽기 트랜잭션 안에서 부른다.
 * 기본 경로는 {@code idx_tx_user_date (user_id, transacted_on DESC, id DESC) WHERE deleted_at IS NULL}이다.
 * <p>
 * 집계 포함 행({@link #COUNTED}): 일반 거래({@code entry_kind = NORMAL}), 집계 포함({@code is_excluded = FALSE}: 카드대금 이체 양방향·
 * 환불 매칭 원거래·삭제된 수동 거래 제외), 삭제되지 않음. 취소 행({@code REFUND})은 항상 집계 제외 행이라 빠진다.
 */
@Component
public class SpendingQueries {

    static final String COUNTED = "t.user_id = ? AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE "
            + "AND t.deleted_at IS NULL";

    /** (지출/수입, 카테고리, 소비 유형, 이상 여부)별 건수·합계 */
    record Group(String txType, String category, String expenseType, boolean anomaly, int count, BigInteger amount) {
    }

    /** 월별 지출 합계 */
    record Month(YearMonth month, BigInteger amount) {
    }

    /** 이상 지출 목록 행 */
    record AnomalyRow(long id, LocalDate transactedOn, String description, String category, long amount,
                      String reason, BigDecimal score) {
    }

    private final JdbcTemplate jdbc;

    public SpendingQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Group> groups(long userId, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT t.tx_type, t.category, t.expense_type, t.is_anomaly, count(*), sum(t.amount_krw) "
                        + "FROM transactions t WHERE " + COUNTED + " AND t.transacted_on BETWEEN ? AND ? "
                        + "GROUP BY t.tx_type, t.category, t.expense_type, t.is_anomaly",
                (rs, n) -> new Group(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getInt(5),
                        rs.getBigDecimal(6).toBigIntegerExact()),
                userId, Date.valueOf(from), Date.valueOf(to));
    }

    /** [from, to]의 월별 지출 합계. 거래가 없는 달은 결과에 없다(호출자가 0으로 채운다) */
    List<Month> monthlySpent(long userId, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT date_trunc('month', t.transacted_on)::date, sum(t.amount_krw) FROM transactions t "
                        + "WHERE " + COUNTED + " AND t.tx_type = 'EXPENSE' AND t.transacted_on BETWEEN ? AND ? "
                        + "GROUP BY 1",
                (rs, n) -> new Month(YearMonth.from(rs.getObject(1, LocalDate.class)),
                        rs.getBigDecimal(2).toBigIntegerExact()),
                userId, Date.valueOf(from), Date.valueOf(to));
    }

    /**
     * 기간 안의 이상 지출 (거래일·id 내림차순, limit + 1건). 이상 지출은 CHECK상 집계 포함 행이다({@code ck_tx_anomaly_active}).
     * 소비 요약의 {@code anomalySpent}와 같은 행이다.
     */
    List<AnomalyRow> anomalies(long userId, LocalDate from, LocalDate to, LocalDate afterDate, Long afterId, int fetch) {
        List<Object> params = new ArrayList<>(List.of(userId, Date.valueOf(from), Date.valueOf(to)));
        String cursor = "";
        if (afterDate != null) {
            cursor = " AND (t.transacted_on < ? OR (t.transacted_on = ? AND t.id < ?))";
            params.add(Date.valueOf(afterDate));
            params.add(Date.valueOf(afterDate));
            params.add(afterId);
        }
        params.add(fetch);
        return jdbc.query("SELECT t.id, t.transacted_on, t.description, t.category, t.amount_krw, t.anomaly_reason, "
                        + "t.anomaly_score FROM transactions t WHERE " + COUNTED + " AND t.tx_type = 'EXPENSE' "
                        + "AND t.is_anomaly = TRUE AND t.transacted_on BETWEEN ? AND ?" + cursor
                        + " ORDER BY t.transacted_on DESC, t.id DESC LIMIT ?",
                (rs, n) -> new AnomalyRow(rs.getLong(1), rs.getObject(2, LocalDate.class), rs.getString(3),
                        rs.getString(4), rs.getLong(5), rs.getString(6), rs.getBigDecimal(7)),
                params.toArray());
    }
}
