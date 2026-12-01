package com.soloproject.backend.outbox;

/**
 * 처리기가 업무 판단으로 알리는 실패 (예: {@link OutboxErrorCode#FORECAST_OUT_OF_RANGE}).
 * 메타데이터는 {@link OutboxFailurePolicy}가 정제해서 저장하며, 원본 값·거래 설명을 넣지 않는다.
 */
public class StageFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final OutboxErrorCode code;
    private final String detail;

    public StageFailure(OutboxErrorCode code, String detail) {
        super(code.name());
        if (code == OutboxErrorCode.CIRCUIT_OPEN) {
            throw new IllegalArgumentException("CIRCUIT_OPEN is not a failure");
        }
        this.code = code;
        this.detail = detail;
    }

    public StageFailure(OutboxErrorCode code) {
        this(code, null);
    }

    public OutboxErrorCode code() {
        return code;
    }

    /** 사전에 정한 짧은 규칙·필드 이름만 (없으면 null) */
    public String detail() {
        return detail;
    }
}
