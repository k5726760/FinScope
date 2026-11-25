package com.soloproject.backend.ingestion;

/** 행 단위 실패 (SPEC §2.5 ⑤). row는 헤더를 뺀 CSV 레코드 순번(1부터), reason은 {@link RowFailureReason} 이름 */
public record RowFailure(int row, String reason) {

    public static RowFailure of(int row, RowFailureReason reason) {
        return new RowFailure(row, reason.name());
    }
}
