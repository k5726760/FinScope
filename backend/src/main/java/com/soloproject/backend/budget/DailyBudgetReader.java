package com.soloproject.backend.budget;

import java.math.BigInteger;
import java.sql.Date;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 일일 예산 조회의 원장 읽기 (SPEC §3.F·§3.G). 짧은 읽기 전용 트랜잭션에서 기간의 날짜별 변동비 합계를 읽는다.
 * 합계 조건은 예산 초과 알림({@code ForecastWriter.budgetAlerts})과 같다: 지출·일반 거래·집계 포함·삭제 안 됨·VARIABLE(이상 지출 포함).
 */
@Component
public class DailyBudgetReader {

    private final JdbcTemplate jdbc;

    public DailyBudgetReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** [from, to]의 날짜별 변동비 합계. 지출이 없는 날은 결과에 없다(호출자가 0으로 채운다) */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<LocalDate, BigInteger> variableSpent(long userId, LocalDate from, LocalDate to) {
        Map<LocalDate, BigInteger> spent = new HashMap<>();
        jdbc.query("""
                SELECT t.transacted_on, sum(t.amount_krw) FROM transactions t
                 WHERE t.user_id = ? AND t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE
                   AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE' AND t.transacted_on BETWEEN ? AND ?
                 GROUP BY t.transacted_on""",
                rs -> {
                    spent.put(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2).toBigIntegerExact());
                }, userId, Date.valueOf(from), Date.valueOf(to));
        return spent;
    }
}
