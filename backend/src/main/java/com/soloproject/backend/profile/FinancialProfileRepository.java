package com.soloproject.backend.profile;

import java.time.Instant;
import java.time.LocalDate;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FinancialProfileRepository extends JpaRepository<FinancialProfile, Long> {

    /**
     * 최초 생성. 같은 사용자가 동시에 생성하면 두 번째는 첫 트랜잭션이 끝난 뒤 0건이 된다(PK 충돌을 예외로 잡지 않음).
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                pay_anchor_date, work_days, expected_monthly_income, target_savings, version, updated_at)
            VALUES (:userId, :currentBalance, :balanceAsOf, :payCycle, :payAmount, :payday, :payAnchorDate,
                :workDays, :expectedMonthlyIncome, :targetSavings, 0, :now)
            ON CONFLICT (user_id) DO NOTHING
            """)
    int insertIfAbsent(@Param("userId") long userId, @Param("currentBalance") long currentBalance,
                       @Param("balanceAsOf") LocalDate balanceAsOf, @Param("payCycle") String payCycle,
                       @Param("payAmount") long payAmount, @Param("payday") Integer payday,
                       @Param("payAnchorDate") LocalDate payAnchorDate, @Param("workDays") Integer workDays,
                       @Param("expectedMonthlyIncome") Long expectedMonthlyIncome,
                       @Param("targetSavings") long targetSavings,
                       @Param("now") Instant now);
}
