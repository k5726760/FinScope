package com.soloproject.backend.maintenance;

/**
 * 점검 판정 상태 (SPEC §10.7, PX X9). {@code ON}·{@code OFF}는 저장된 값이고, {@code UNKNOWN}은 조회 실패로 저장 값을 확인할 수 없는 판정 상태다
 * (DB에 저장하지 않는다). {@code UNKNOWN}은 {@code OFF}가 아니다: 차단 대상 API를 통과시키지 않는다.
 */
public enum ServiceMode {
    ON, OFF, UNKNOWN
}
