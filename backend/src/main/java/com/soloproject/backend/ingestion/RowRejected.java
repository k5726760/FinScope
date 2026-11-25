package com.soloproject.backend.ingestion;

/** 어댑터 내부용: 한 행을 첫 번째 실패 사유로 거부한다 (스택 트레이스 없음) */
final class RowRejected extends RuntimeException {

    private static final long serialVersionUID = 1L;

    final RowFailureReason reason;

    RowRejected(RowFailureReason reason) {
        super(reason.name(), null, false, false);
        this.reason = reason;
    }
}
