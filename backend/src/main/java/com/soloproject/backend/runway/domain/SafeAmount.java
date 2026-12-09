package com.soloproject.backend.runway.domain;

import java.math.BigDecimal;

/**
 * JavaScript 안전 정수 범위 검사 (SPEC §2.3, G4). 표시 반올림 전의 <b>정확한 값</b>으로 검사하므로
 * 반올림으로 범위 초과를 숨기지 않는다(예: −9,007,199,254,740,991.5는 표시값이 범위 안이어도 초과).
 */
public final class SafeAmount {

    /** 2^53 − 1 = 9,007,199,254,740,991 */
    public static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private static final BigDecimal MAX = BigDecimal.valueOf(MAX_SAFE_INTEGER);

    private SafeAmount() {
    }

    /** |value| ≤ 2^53 − 1이면 그대로 돌려주고, 아니면 {@code AMOUNT_OUT_OF_RANGE} */
    public static BigDecimal check(BigDecimal value, String what) {
        if (value.abs().compareTo(MAX) > 0) {
            throw new SimulationException(SimulationException.Reason.AMOUNT_OUT_OF_RANGE, what + " is out of the safe integer range");
        }
        return value;
    }

    public static long check(long value, String what) {
        if (value > MAX_SAFE_INTEGER || value < -MAX_SAFE_INTEGER) {
            throw new SimulationException(SimulationException.Reason.AMOUNT_OUT_OF_RANGE, what + " is out of the safe integer range");
        }
        return value;
    }
}
