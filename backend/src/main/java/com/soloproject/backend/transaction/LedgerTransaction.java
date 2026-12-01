package com.soloproject.backend.transaction;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.soloproject.backend.ledger.domain.DescriptionNormalizer;
import com.soloproject.backend.ledger.domain.StandardCategories;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * transactions (SCHEMA §5). 컬럼 이름은 모두 @Column으로 명시한다 (AGENTS §1.3).
 * FK(import_id, refund_of_id)는 P3에서 연관관계 없이 ID 값으로 다룬다.
 * {@code version}은 JPA @Version: 값이 실제로 바뀐 경우에만 UPDATE가 나가고 1 오른다 (SPEC §2.7).
 */
@Entity
@Table(name = "transactions")
public class LedgerTransaction {

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_CSV = "CSV";
    public static final String EXPENSE = "EXPENSE";
    public static final String INCOME = "INCOME";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "user_id", nullable = false)
    private long userId;

    @Column(name = "import_id")
    private Long importId;

    @Column(name = "source", nullable = false, length = 10)
    private String source;

    @Column(name = "transacted_on", nullable = false)
    private LocalDate transactedOn;

    @Column(name = "description", nullable = false, length = 200)
    private String description;

    @Column(name = "normalized_description", nullable = false, length = 200)
    private String normalizedDescription;

    @Column(name = "amount_krw", nullable = false)
    private long amountKrw;

    @Column(name = "original_amount", precision = 15, scale = 2)
    private BigDecimal originalAmount;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "original_currency", length = 3)
    private String originalCurrency;

    @Column(name = "tx_type", nullable = false, length = 10)
    private String txType;

    @Column(name = "entry_kind", nullable = false, length = 10)
    private String entryKind;

    @Column(name = "refund_of_id")
    private Long refundOfId;

    @Column(name = "category", nullable = false, length = 50)
    private String category;

    @Column(name = "account_name", length = 50)
    private String accountName;

    @Column(name = "expense_type", length = 20)
    private String expenseType;

    @Column(name = "classification_reason", length = 30)
    private String classificationReason;

    @Column(name = "is_user_overridden", nullable = false)
    private boolean userOverridden;

    @Column(name = "billing_day")
    private Short billingDay;

    @Column(name = "is_excluded", nullable = false)
    private boolean excluded;

    @Column(name = "exclusion_reason", length = 20)
    private String exclusionReason;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "is_anomaly", nullable = false)
    private boolean anomaly;

    @Column(name = "anomaly_score", precision = 18, scale = 3)
    private BigDecimal anomalyScore;

    @Column(name = "anomaly_reason", length = 30)
    private String anomalyReason;

    @Column(name = "anomaly_checked_at")
    private Instant anomalyCheckedAt;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "row_fingerprint", nullable = false, length = 64)
    private String rowFingerprint;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected LedgerTransaction() {
    }

    /** 수동 등록 거래 (SPEC §2.1, §2.4): fingerprint는 멱등성 키 기반 */
    public static LedgerTransaction manual(long userId, ManualFields f, String rowFingerprint, Instant now) {
        LedgerTransaction t = new LedgerTransaction();
        t.userId = userId;
        t.source = SOURCE_MANUAL;
        t.entryKind = "NORMAL";
        t.rowFingerprint = rowFingerprint;
        t.createdAt = now;
        t.applyLedgerFields(f, now);
        return t;
    }

    /** 원장 값 반영 + 분석 결과 초기화 (SPEC §2.7 수정 2·3단계) */
    public void applyLedgerFields(ManualFields f, Instant now) {
        this.transactedOn = f.transactedOn();
        this.description = f.description();
        this.normalizedDescription = DescriptionNormalizer.normalize(f.description());
        this.amountKrw = f.amount();
        this.txType = f.txType();
        this.category = f.category();
        this.accountName = f.accountName();
        resetAnalysis();
        this.updatedAt = now;
    }

    /**
     * 분석 결과 초기화. 지출이면 UNCLASSIFIED(단, 사용자 확정값이고 여전히 지출이면 유지),
     * 수입 또는 카드대금 이체(집계 제외)면 expense_type = NULL, 확정 해제. billing_day·이상 판정도 초기화.
     */
    private void resetAnalysis() {
        boolean cardPayment = StandardCategories.isCardPayment(category);
        this.excluded = cardPayment;
        this.exclusionReason = cardPayment ? "CARD_PAYMENT" : null;
        if (!EXPENSE.equals(txType) || cardPayment) {
            this.expenseType = null;
            this.userOverridden = false;
            this.classificationReason = null;
        } else if (!userOverridden) {
            this.expenseType = "UNCLASSIFIED";
            this.classificationReason = null;
        }
        this.billingDay = null;
        this.anomaly = false;
        this.anomalyScore = null;
        this.anomalyReason = null;
        this.anomalyCheckedAt = null;
    }

    /** 소프트 삭제 (SPEC §2.7) */
    public void softDelete(Instant now) {
        this.deletedAt = now;
        this.excluded = true;
        this.exclusionReason = "MANUAL_DELETED";
        this.anomaly = false;
        this.updatedAt = now;
    }

    /**
     * 사용자 분류 확정 (SPEC §3.A 우선순위 1, §3.C). 바뀌었으면 true.
     * VARIABLE이 아니게 되면 이상 판정을 바로 해제한다.
     */
    public boolean confirmExpenseType(String newType, Instant now) {
        if (userOverridden && newType.equals(expenseType)) {
            return false;
        }
        this.expenseType = newType;
        this.userOverridden = true;
        this.classificationReason = "USER_OVERRIDE";
        if (!"FIXED".equals(newType)) {
            this.billingDay = null;
        }
        if (!"VARIABLE".equals(newType)) {
            this.anomaly = false;
            this.anomalyReason = null;
            this.anomalyScore = null;
        }
        this.updatedAt = now;
        return true;
    }

    public ManualFields ledgerFields() {
        return new ManualFields(transactedOn, description, amountKrw, txType, category, accountName);
    }

    public boolean isManual() { return SOURCE_MANUAL.equals(source); }
    public boolean isDeleted() { return deletedAt != null; }
    /** 분류 확정 대상: 지출, 일반 거래, 카드대금 이체 아님 */
    public boolean isClassifiable() {
        return EXPENSE.equals(txType) && "NORMAL".equals(entryKind) && !"CARD_PAYMENT".equals(exclusionReason);
    }

    public Long getId() { return id; }
    public long getUserId() { return userId; }
    public String getSource() { return source; }
    public LocalDate getTransactedOn() { return transactedOn; }
    public String getDescription() { return description; }
    public String getNormalizedDescription() { return normalizedDescription; }
    public long getAmountKrw() { return amountKrw; }
    public BigDecimal getOriginalAmount() { return originalAmount; }
    public String getOriginalCurrency() { return originalCurrency; }
    public String getTxType() { return txType; }
    public String getEntryKind() { return entryKind; }
    public String getCategory() { return category; }
    public String getAccountName() { return accountName; }
    public String getExpenseType() { return expenseType; }
    public String getClassificationReason() { return classificationReason; }
    public boolean isUserOverridden() { return userOverridden; }
    public boolean isExcluded() { return excluded; }
    public String getExclusionReason() { return exclusionReason; }
    public boolean isAnomaly() { return anomaly; }
    public BigDecimal getAnomalyScore() { return anomalyScore; }
    public long getVersion() { return version; }
}
