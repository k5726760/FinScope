package com.soloproject.backend.ingestion;

/** 컬럼 길이 한도 (SCHEMA §5: description·normalized_description VARCHAR(200), account_name VARCHAR(50)) */
public final class IngestionLimits {

    public static final int DESCRIPTION_MAX = 200;
    public static final int ACCOUNT_NAME_MAX = 50;

    private IngestionLimits() {
    }
}
