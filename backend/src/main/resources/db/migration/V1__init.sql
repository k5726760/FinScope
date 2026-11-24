-- V1: 초기 스키마 (SCHEMA.md v4.6 §0~10)
-- 공통: PK는 BIGINT IDENTITY, 일시는 TIMESTAMPTZ(UTC 저장), 금액은 원 단위 BIGINT, 상태값은 VARCHAR + CHECK.
-- 사용자 데이터 FK는 ON DELETE CASCADE. 부분 유니크는 CREATE UNIQUE INDEX ... WHERE 로 만든다.
-- NULL이 될 수 있는 컬럼을 =, IN으로 비교하는 CHECK는 COALESCE 또는 IS NOT DISTINCT FROM을 쓴다 (AGENTS §8).

-- ===================================================================== 1. users
CREATE TABLE users (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email            VARCHAR(100) NOT NULL,
    password_hash    VARCHAR(255) NOT NULL,
    role             VARCHAR(20)  NOT NULL,
    ledger_version   BIGINT       NOT NULL DEFAULT 0,
    analysis_version BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_users_role CHECK (role IN ('ROLE_USER', 'ROLE_ADMIN'))
);
CREATE UNIQUE INDEX uq_users_email_lower ON users (lower(email));

-- ===================================================================== 2. financial_profiles
CREATE TABLE financial_profiles (
    user_id         BIGINT      PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    current_balance BIGINT      NOT NULL,
    balance_as_of   DATE        NOT NULL,
    pay_cycle       VARCHAR(10) NOT NULL,
    pay_amount      BIGINT      NOT NULL,
    payday          SMALLINT    NULL,
    pay_anchor_date DATE        NULL,
    target_savings  BIGINT      NOT NULL DEFAULT 0,
    version         BIGINT      NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_fp_current_balance CHECK (current_balance >= 0),
    CONSTRAINT ck_fp_pay_cycle CHECK (pay_cycle IN ('MONTHLY', 'BIWEEKLY')),
    CONSTRAINT ck_fp_pay_amount CHECK (pay_amount >= 0),
    CONSTRAINT ck_fp_payday CHECK (payday BETWEEN 1 AND 28),
    CONSTRAINT ck_fp_target_savings CHECK (target_savings >= 0),
    CONSTRAINT ck_fp_pay_cycle_fields CHECK (
        (pay_cycle = 'MONTHLY' AND payday IS NOT NULL AND pay_anchor_date IS NULL)
        OR (pay_cycle = 'BIWEEKLY' AND payday IS NULL AND pay_anchor_date IS NOT NULL))
);

-- ===================================================================== 3. import_batches
CREATE TABLE import_batches (
    id                      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id                 BIGINT         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    source_type             VARCHAR(30)    NOT NULL,
    original_filename       VARCHAR(255)   NOT NULL,
    file_sha256             CHAR(64)       NOT NULL,
    exchange_rate           NUMERIC(12, 4) NULL,
    file_path               VARCHAR(500)   NOT NULL,
    status                  VARCHAR(20)    NOT NULL,
    claim_token             UUID           NULL,
    locked_until            TIMESTAMPTZ    NULL,
    attempt_count           SMALLINT       NOT NULL DEFAULT 0,
    period_start            DATE           NULL,
    period_end              DATE           NULL,
    total_rows              INT            NULL,
    inserted_count          INT            NOT NULL DEFAULT 0,
    skipped_duplicate_count INT            NOT NULL DEFAULT 0,
    failed_count            INT            NOT NULL DEFAULT 0,
    failed_rows             JSONB          NULL,
    error_message           VARCHAR(500)   NULL,
    created_at              TIMESTAMPTZ    NOT NULL DEFAULT now(),
    started_at              TIMESTAMPTZ    NULL,
    completed_at            TIMESTAMPTZ    NULL,
    CONSTRAINT ck_import_source_type CHECK (source_type IN ('KAGGLE_SAMPLE', 'DOMESTIC_CARD')),
    CONSTRAINT ck_import_status CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_import_claim CHECK ((status = 'PROCESSING') = (claim_token IS NOT NULL AND locked_until IS NOT NULL)),
    CONSTRAINT ck_import_period CHECK (
        status <> 'COMPLETED' OR (period_start IS NOT NULL AND period_end IS NOT NULL AND period_start <= period_end))
);
CREATE INDEX idx_import_claimable ON import_batches (created_at) WHERE status = 'PENDING';
CREATE INDEX idx_import_lease ON import_batches (locked_until) WHERE status = 'PROCESSING';
CREATE UNIQUE INDEX uq_import_in_progress ON import_batches (user_id) WHERE status IN ('PENDING', 'PROCESSING');
CREATE UNIQUE INDEX uq_import_completed_file ON import_batches (user_id, file_sha256) WHERE status = 'COMPLETED';
CREATE INDEX idx_import_user_created ON import_batches (user_id, created_at DESC, id DESC);
CREATE INDEX idx_import_user_period ON import_batches (user_id, period_start, period_end) WHERE status = 'COMPLETED';

-- ===================================================================== 4. idempotency_keys
CREATE TABLE idempotency_keys (
    user_id         BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    idem_key        VARCHAR(100) NOT NULL,
    request_hash    CHAR(64)     NOT NULL,
    response_status SMALLINT     NULL,
    response_body   JSONB        NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_idempotency_keys PRIMARY KEY (user_id, idem_key)
);
CREATE INDEX idx_idem_expires ON idempotency_keys (expires_at);

-- ===================================================================== 5. transactions
CREATE TABLE transactions (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id                BIGINT         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    import_id              BIGINT         NULL REFERENCES import_batches (id) ON DELETE SET NULL,
    source                 VARCHAR(10)    NOT NULL,
    transacted_on          DATE           NOT NULL,
    description            VARCHAR(200)   NOT NULL,
    normalized_description VARCHAR(200)   NOT NULL,
    amount_krw             BIGINT         NOT NULL,
    original_amount        NUMERIC(15, 2) NULL,
    original_currency      CHAR(3)        NULL,
    tx_type                VARCHAR(10)    NOT NULL,
    entry_kind             VARCHAR(10)    NOT NULL DEFAULT 'NORMAL',
    refund_of_id           BIGINT         NULL REFERENCES transactions (id),   -- ON DELETE 없음 = NO ACTION (SCHEMA §5)
    category               VARCHAR(50)    NOT NULL,
    account_name           VARCHAR(50)    NULL,
    expense_type           VARCHAR(20)    NULL,
    classification_reason  VARCHAR(30)    NULL,
    is_user_overridden     BOOLEAN        NOT NULL DEFAULT FALSE,
    billing_day            SMALLINT       NULL,
    is_excluded            BOOLEAN        NOT NULL DEFAULT FALSE,
    exclusion_reason       VARCHAR(20)    NULL,
    deleted_at             TIMESTAMPTZ    NULL,
    is_anomaly             BOOLEAN        NOT NULL DEFAULT FALSE,
    anomaly_score          NUMERIC(8, 3)  NULL,
    anomaly_reason         VARCHAR(30)    NULL,
    anomaly_checked_at     TIMESTAMPTZ    NULL,
    row_fingerprint        CHAR(64)       NOT NULL,
    version                BIGINT         NOT NULL DEFAULT 0,
    created_at             TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_tx_user_fingerprint UNIQUE (user_id, row_fingerprint),
    CONSTRAINT ck_tx_source CHECK (source IN ('CSV', 'MANUAL')),
    CONSTRAINT ck_tx_amount_positive CHECK (amount_krw > 0),
    CONSTRAINT ck_tx_tx_type CHECK (tx_type IN ('INCOME', 'EXPENSE')),
    CONSTRAINT ck_tx_entry_kind CHECK (entry_kind IN ('NORMAL', 'REFUND')),
    CONSTRAINT ck_tx_expense_type CHECK (expense_type IN ('FIXED', 'VARIABLE', 'UNCLASSIFIED')),
    CONSTRAINT ck_tx_classification_reason CHECK (
        classification_reason IN ('USER_OVERRIDE', 'CATEGORY_RULE', 'RECURRING_PATTERN', 'DEFAULT')),
    CONSTRAINT ck_tx_billing_day_range CHECK (billing_day BETWEEN 1 AND 31),
    CONSTRAINT ck_tx_exclusion_reason_values CHECK (
        exclusion_reason IN ('CARD_PAYMENT', 'REFUND_MATCHED', 'REFUND_UNMATCHED', 'MANUAL_DELETED')),
    CONSTRAINT ck_tx_anomaly_reason_values CHECK (
        anomaly_reason IN ('Z_SCORE', 'INSUFFICIENT_SAMPLES', 'ZERO_VARIANCE', 'BASELINE_TOO_LARGE')),
    CONSTRAINT ck_tx_income_no_expense_type CHECK (tx_type = 'EXPENSE' OR expense_type IS NULL),
    CONSTRAINT ck_tx_override_confirmed CHECK (
        NOT is_user_overridden OR COALESCE(expense_type IN ('FIXED', 'VARIABLE'), FALSE)),
    CONSTRAINT ck_tx_billing_day_fixed CHECK (billing_day IS NULL OR expense_type IS NOT DISTINCT FROM 'FIXED'),
    CONSTRAINT ck_tx_currency_pair CHECK ((original_amount IS NULL) = (original_currency IS NULL)),
    CONSTRAINT ck_tx_exclusion_reason CHECK (is_excluded = (exclusion_reason IS NOT NULL)),
    CONSTRAINT ck_tx_deleted_reason CHECK (
        (deleted_at IS NOT NULL) = (exclusion_reason IS NOT DISTINCT FROM 'MANUAL_DELETED')),
    CONSTRAINT ck_tx_deleted_manual_only CHECK (deleted_at IS NULL OR source = 'MANUAL'),
    CONSTRAINT ck_tx_refund_csv_only CHECK (entry_kind = 'NORMAL' OR source = 'CSV'),
    CONSTRAINT ck_tx_unclassifiable_rows CHECK (
        NOT (exclusion_reason IS NOT DISTINCT FROM 'CARD_PAYMENT' OR entry_kind = 'REFUND') OR expense_type IS NULL),
    CONSTRAINT ck_tx_anomaly_reason CHECK (NOT is_anomaly OR anomaly_reason IS NOT DISTINCT FROM 'Z_SCORE'),
    CONSTRAINT ck_tx_anomaly_active CHECK (NOT (is_anomaly AND is_excluded)),
    CONSTRAINT ck_tx_refund_expense CHECK (entry_kind = 'NORMAL' OR tx_type = 'EXPENSE'),
    CONSTRAINT ck_tx_refund_excluded CHECK (
        entry_kind = 'NORMAL' OR COALESCE(exclusion_reason IN ('REFUND_MATCHED', 'REFUND_UNMATCHED'), FALSE)),
    CONSTRAINT ck_tx_refund_link CHECK (
        (refund_of_id IS NOT NULL) = (entry_kind = 'REFUND' AND exclusion_reason IS NOT DISTINCT FROM 'REFUND_MATCHED')),
    CONSTRAINT ck_tx_refund_not_self CHECK (refund_of_id IS DISTINCT FROM id)
);
CREATE UNIQUE INDEX uq_tx_refund_of ON transactions (refund_of_id) WHERE refund_of_id IS NOT NULL;
CREATE INDEX idx_tx_user_date ON transactions (user_id, transacted_on DESC, id DESC) WHERE deleted_at IS NULL;
CREATE INDEX idx_tx_user_expense_active ON transactions (user_id, transacted_on) INCLUDE (amount_krw, expense_type)
    WHERE tx_type = 'EXPENSE' AND entry_kind = 'NORMAL' AND is_excluded = FALSE AND is_anomaly = FALSE;
CREATE INDEX idx_tx_user_category_date ON transactions (user_id, category, transacted_on);
CREATE INDEX idx_tx_unclassified ON transactions (user_id) WHERE expense_type = 'UNCLASSIFIED';
CREATE INDEX idx_tx_import ON transactions (import_id);
CREATE INDEX idx_tx_refund_candidates ON transactions (user_id, account_name, normalized_description, amount_krw, transacted_on)
    WHERE entry_kind = 'NORMAL' AND tx_type = 'EXPENSE' AND source = 'CSV';
CREATE INDEX idx_tx_refund_unmatched ON transactions (user_id) WHERE exclusion_reason = 'REFUND_UNMATCHED';

-- ===================================================================== 6. monthly_pattern_snapshots
CREATE TABLE monthly_pattern_snapshots (
    id                        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id                   BIGINT         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    target_month              DATE           NOT NULL,
    as_of_date                DATE           NOT NULL,
    ledger_version            BIGINT         NOT NULL,
    analysis_version          BIGINT         NOT NULL,
    profile_version           BIGINT         NOT NULL,
    fixed_monthly_total       BIGINT         NOT NULL,
    variable_daily_average    NUMERIC(15, 2) NOT NULL,
    predicted_monthly_expense BIGINT         NOT NULL,
    fixed_schedule            JSONB          NOT NULL DEFAULT '[]',
    anomaly_total             BIGINT         NOT NULL DEFAULT 0,
    basis_months              SMALLINT       NOT NULL,
    observed_days             INT            NOT NULL,
    low_confidence            BOOLEAN        NOT NULL DEFAULT FALSE,
    analytics_version         VARCHAR(20)    NOT NULL,
    generated_at              TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_snapshot_user_month UNIQUE (user_id, target_month),
    CONSTRAINT ck_snapshot_target_month_first_day CHECK (EXTRACT(DAY FROM target_month) = 1),
    CONSTRAINT ck_snapshot_as_of_month CHECK (date_trunc('month', as_of_date)::date = target_month)
);
CREATE INDEX idx_snapshot_user_generated ON monthly_pattern_snapshots (user_id, generated_at DESC);

-- ===================================================================== 7. outbox_events
CREATE TABLE outbox_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id       UUID         NOT NULL,
    aggregate_type VARCHAR(30)  NOT NULL,
    aggregate_id   BIGINT       NOT NULL,
    user_id        BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    event_type     VARCHAR(50)  NOT NULL,
    payload        JSONB        NOT NULL,
    status         VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    claim_token    UUID         NULL,
    locked_until   TIMESTAMPTZ  NULL,
    retry_count    SMALLINT     NOT NULL DEFAULT 0,
    next_retry_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error     VARCHAR(500) NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ  NULL,
    CONSTRAINT uq_outbox_event_id UNIQUE (event_id),
    CONSTRAINT ck_outbox_event_type CHECK (
        event_type IN ('ClassificationRequested', 'AnomalyCheckRequested', 'ForecastRequested')),
    CONSTRAINT ck_outbox_status CHECK (status IN ('PENDING', 'PROCESSING', 'PUBLISHED', 'DEAD')),
    CONSTRAINT ck_outbox_claim CHECK ((status = 'PROCESSING') = (claim_token IS NOT NULL AND locked_until IS NOT NULL))
);
CREATE INDEX idx_outbox_pending ON outbox_events (next_retry_at) WHERE status = 'PENDING';
CREATE INDEX idx_outbox_lease ON outbox_events (locked_until) WHERE status = 'PROCESSING';
CREATE INDEX idx_outbox_user_processing ON outbox_events (user_id) WHERE status = 'PROCESSING';

-- ===================================================================== 8. processed_events (확장용, MVP 미사용)
CREATE TABLE processed_events (
    consumer     VARCHAR(50) NOT NULL,
    event_id     UUID        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_processed_events PRIMARY KEY (consumer, event_id)
);

-- ===================================================================== 9. alerts
CREATE TABLE alerts (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    transaction_id BIGINT       NULL REFERENCES transactions (id) ON DELETE CASCADE,
    alert_type     VARCHAR(30)  NOT NULL,
    alert_date     DATE         NOT NULL,
    message        VARCHAR(255) NOT NULL,
    payload        JSONB        NULL,
    is_read        BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_alert_type CHECK (alert_type IN ('ANOMALY_DETECTED', 'DAILY_BUDGET_EXCEEDED'))
);
CREATE UNIQUE INDEX uq_alert_anomaly_tx ON alerts (transaction_id) WHERE alert_type = 'ANOMALY_DETECTED';
CREATE UNIQUE INDEX uq_alert_budget_daily ON alerts (user_id, alert_date) WHERE alert_type = 'DAILY_BUDGET_EXCEEDED';
CREATE INDEX idx_alerts_user_created ON alerts (user_id, created_at DESC, id DESC);
CREATE INDEX idx_alerts_unread ON alerts (user_id, created_at DESC, id DESC) WHERE is_read = FALSE;
