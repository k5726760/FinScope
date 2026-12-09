package com.soloproject.backend.runway.domain;

/**
 * 런웨이·소득 시뮬레이션 계산기의 업무 오류. 계산기는 Spring·HTTP에 의존하지 않으므로 공개 오류 코드({@code ErrorCode})를
 * 직접 쓰지 않고 같은 이름의 사유만 담는다. API 계층(P6-3·6-4)이 {@link Reason} 이름과 같은 공개 코드로 바꾼다.
 * <p>입력 계약 위반(음수 잔액, 주기·필드 조합 오류 등)은 API 계층이 먼저 {@code 400}으로 막으므로 계산기에서는
 * {@link IllegalArgumentException}(프로그래밍 오류)으로 거부한다.
 */
public final class SimulationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 공개 오류 코드와 같은 이름 (SPEC §6) */
    public enum Reason {
        /** 계산값이 JavaScript 안전 정수 범위 ±(2^53 − 1)를 벗어남 (SPEC §2.3, 422) */
        AMOUNT_OUT_OF_RANGE
        // INVALID_INCOME_INCREASE는 2026-12-03 P6-7d 개선 WU-C(급여 인상 전용 API를 소득 시뮬레이션으로 교체)에서 제거했다
    }

    private final Reason reason;

    public SimulationException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
