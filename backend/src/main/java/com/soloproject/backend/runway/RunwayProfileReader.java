package com.soloproject.backend.runway;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

/**
 * 프로필 1건을 짧은 읽기 전용 트랜잭션에서 읽는다 (P6-3, SPEC §1.4 "공개 조회 정합성" ②).
 * <ul>
 *   <li>{@link TransactionTemplate}으로 트랜잭션을 직접 연다: 같은 클래스 안의 {@code @Transactional} 자기 호출 문제가 없다.</li>
 *   <li>JPA를 쓰지 않고 SQL로 읽는다: 영속성 컨텍스트(1차 캐시)의 이전 값이 아니라 DB의 현재 {@code version}을 본다.</li>
 *   <li>행 잠금을 걸지 않는다(정합성은 버전 비교로 판단). 결과는 불변 {@link RunwayProfile}이라 트랜잭션 밖에서 추가 DB 접근이 없다.</li>
 * </ul>
 */
@Component
public class RunwayProfileReader {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTx;

    public RunwayProfileReader(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
    }

    /** 인증된 사용자의 프로필 (user_id 조건으로만 읽는다, AGENTS §5) */
    public Optional<RunwayProfile> read(long userId) {
        List<RunwayProfile> rows = readTx.execute(s -> jdbc.query("""
                SELECT version, current_balance, balance_as_of, pay_cycle, pay_amount, payday, pay_anchor_date,
                       target_savings, work_days, expected_monthly_income
                  FROM financial_profiles WHERE user_id = ?""",
                (rs, i) -> new RunwayProfile(rs.getLong("version"), rs.getLong("current_balance"),
                        rs.getObject("balance_as_of", java.time.LocalDate.class), PayCycle.fromDatabase(rs.getString("pay_cycle")),
                        rs.getLong("pay_amount"), rs.getObject("payday", Integer.class),
                        rs.getObject("pay_anchor_date", java.time.LocalDate.class), rs.getLong("target_savings"),
                        WorkDays.fromDatabase(rs.getObject("work_days", Integer.class)),
                        rs.getObject("expected_monthly_income", Long.class)), userId));
        return rows == null || rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
}
