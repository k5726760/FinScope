package com.soloproject.backend.profile;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * financial_profiles (SCHEMA §2). 사용자와 1:1, PK = user_id.
 * {@code version}은 JPA {@code @Version} 낙관적 락이다. 값이 실제로 바뀐 경우에만 UPDATE가 나가고 버전이 오른다.
 */
@Entity
@Table(name = "financial_profiles")
public class FinancialProfile {

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(name = "current_balance", nullable = false)
    private long currentBalance;

    @Column(name = "balance_as_of", nullable = false)
    private LocalDate balanceAsOf;

    @Enumerated(EnumType.STRING)
    @Column(name = "pay_cycle", nullable = false, length = 10)
    private PayCycle payCycle;

    @Column(name = "pay_amount", nullable = false)
    private long payAmount;

    @Column(name = "payday")
    private Short payday;

    @Column(name = "pay_anchor_date")
    private LocalDate payAnchorDate;

    /** DAILY 근무 요일 비트마스크 (V12, PX X11). 그 밖의 주기는 NULL */
    @Column(name = "work_days")
    private Short workDays;

    /** IRREGULAR 예상 월 소득 (V13, PX X12). NULL = 입력 안 함, 0 = 0원 명시. 그 밖의 주기는 NULL */
    @Column(name = "expected_monthly_income")
    private Long expectedMonthlyIncome;

    @Column(name = "target_savings", nullable = false)
    private long targetSavings;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected FinancialProfile() {
    }

    /** 요청 값과 저장 값이 모두 같은지 (같으면 버전·이벤트를 바꾸지 않는다) */
    public boolean sameValues(ProfileValues v) {
        return currentBalance == v.currentBalance() && Objects.equals(balanceAsOf, v.balanceAsOf())
                && payCycle == v.payCycle() && payAmount == v.payAmount()
                && Objects.equals(payday == null ? null : payday.intValue(), v.payday())
                && Objects.equals(payAnchorDate, v.payAnchorDate()) && targetSavings == v.targetSavings()
                && Objects.equals(workDays == null ? null : workDays.intValue(),
                        v.workDays() == null ? null : v.workDays().mask())   // 마스크 비교: 요일 순서만 다른 요청은 같은 값
                && Objects.equals(expectedMonthlyIncome, v.expectedMonthlyIncome());   // null과 0은 다른 값 (X12)
    }

    public void apply(ProfileValues v, Instant now) {
        this.currentBalance = v.currentBalance();
        this.balanceAsOf = v.balanceAsOf();
        this.payCycle = v.payCycle();
        this.payAmount = v.payAmount();
        this.payday = v.payday() == null ? null : v.payday().shortValue();
        this.payAnchorDate = v.payAnchorDate();
        this.workDays = v.workDays() == null ? null : (short) v.workDays().mask();
        this.expectedMonthlyIncome = v.expectedMonthlyIncome();
        this.targetSavings = v.targetSavings();
        this.updatedAt = now;
    }

    public Long getUserId() { return userId; }
    public long getCurrentBalance() { return currentBalance; }
    public LocalDate getBalanceAsOf() { return balanceAsOf; }
    public PayCycle getPayCycle() { return payCycle; }
    public long getPayAmount() { return payAmount; }
    public Integer getPayday() { return payday == null ? null : payday.intValue(); }
    public LocalDate getPayAnchorDate() { return payAnchorDate; }
    public WorkDays getWorkDays() { return WorkDays.fromDatabase(workDays == null ? null : workDays.intValue()); }
    public Long getExpectedMonthlyIncome() { return expectedMonthlyIncome; }
    public long getTargetSavings() { return targetSavings; }
    public long getVersion() { return version; }
    public Instant getUpdatedAt() { return updatedAt; }
}
