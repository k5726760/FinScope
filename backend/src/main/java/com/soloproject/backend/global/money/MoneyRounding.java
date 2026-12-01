package com.soloproject.backend.global.money;

import java.math.RoundingMode;

/** 금전 반올림 규칙 (AGENTS §3). 코드에 RoundingMode를 직접 쓰지 않고 이 상수만 쓴다. */
public final class MoneyRounding {

    public static final RoundingMode CURRENCY_CONVERSION = RoundingMode.HALF_UP; // 환율 변환
    public static final RoundingMode EXPECTED_EXPENSE = RoundingMode.UP;         // 예상 지출 (보수적으로 크게)
    public static final RoundingMode AVAILABLE_BUDGET = RoundingMode.DOWN;       // 가용 예산·환산 월급 (보수적으로 작게)
    public static final int INTERMEDIATE_SCALE = 4;                               // 중간 계산 소수 자릿수
    /** 소수 표시값(일평균·수집 비율, 소수 2자리): Analytics 출력 규칙(P4 A2)과 같은 HALF_UP (2026-11-27 P5 5-7 D12) */
    public static final RoundingMode DECIMAL_DISPLAY = RoundingMode.HALF_UP;

    /** 입력 금액 상한: 999,999,999,999원 (API §1.2) */
    public static final long MAX_INPUT_AMOUNT = 999_999_999_999L;

    private MoneyRounding() {
    }
}
