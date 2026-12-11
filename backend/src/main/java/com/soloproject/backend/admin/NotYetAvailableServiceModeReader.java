package com.soloproject.backend.admin;

import org.springframework.stereotype.Component;

/**
 * X9(점검 모드) 전 임시 구현: 점검 기능이 없으므로 항상 {@code OFF}다. 존재하지 않는 {@code service_mode} 테이블을 조회하지 않는다
 * (2026-12-11 X7 결정 A). X9에서 이 빈을 점검 상태 캐시를 읽는 구현으로 교체한다.
 */
@Component
public class NotYetAvailableServiceModeReader implements ServiceModeReader {

    public static final String OFF = "OFF";

    @Override
    public String currentMode() {
        return OFF;
    }
}
