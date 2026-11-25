package com.soloproject.backend.ingestion;

/** CSV 행 실패 사유 (SPEC §2.5 ⑤). 한 행에는 첫 번째 사유 하나만 기록한다. */
public enum RowFailureReason {
    MISSING_FIELD,
    COLUMN_COUNT_MISMATCH,
    INVALID_DATE,
    FUTURE_DATE,
    INVALID_AMOUNT,
    AMOUNT_OUT_OF_RANGE,
    UNKNOWN_TRANSACTION_TYPE,
    UNKNOWN_CATEGORY,
    INVALID_CANCEL_FLAG,
    CANCEL_FLAG_CONFLICT,
    DESCRIPTION_TOO_LONG,
    ACCOUNT_NAME_TOO_LONG
}
