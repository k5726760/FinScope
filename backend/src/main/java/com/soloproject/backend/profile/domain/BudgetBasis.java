package com.soloproject.backend.profile.domain;

/**
 * 일일 예산의 산정 근거 (SPEC §10.9 R23·§3.F, PX X12). 알림 payload JSONB의 {@code budget_basis}에 이 이름 그대로 저장한다.
 * 키가 없는 기존 알림은 {@link #CONFIRMED}로 읽는다.
 */
public enum BudgetBasis {
    /** 확정 환산 월 소득 기준 (정기 소득 유형·NONE, 예상 소득을 입력하지 않은 IRREGULAR) */
    CONFIRMED,
    /** IRREGULAR의 예상 월 소득 기준 (0원도 이 기준이다). 미래 지급이 보장된 금액이 아니다 */
    EXPECTED_INCOME
}
