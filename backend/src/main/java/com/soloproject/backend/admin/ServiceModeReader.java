package com.soloproject.backend.admin;

/**
 * 운영 요약의 현재 점검 상태 (SPEC §10.5 S3, §10.7). 값은 {@code ON}·{@code OFF}·{@code UNKNOWN}. X9에서 점검 상태 캐시를 읽는 구현으로
 * 바꾼다(2026-12-11 X7 결정 A: X9 전에는 {@link NotYetAvailableServiceModeReader}가 항상 OFF).
 */
public interface ServiceModeReader {

    String currentMode();
}
