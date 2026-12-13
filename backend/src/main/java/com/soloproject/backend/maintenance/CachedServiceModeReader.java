package com.soloproject.backend.maintenance;

import org.springframework.stereotype.Component;

import com.soloproject.backend.admin.ServiceModeReader;

/**
 * 운영 요약의 현재 점검 상태 (SPEC §10.5 S3, PX X9). X7 결정 A의 임시 OFF 구현을 대신해 점검 판정과 같은 캐시({@link ServiceModeCache})를 읽는다
 * (상태 조회 책임은 캐시 하나). 값은 {@code ON}·{@code OFF}·{@code UNKNOWN}.
 */
@Component
public class CachedServiceModeReader implements ServiceModeReader {

    private final ServiceModeCache cache;

    public CachedServiceModeReader(ServiceModeCache cache) {
        this.cache = cache;
    }

    @Override
    public String currentMode() {
        return cache.current().mode().name();
    }
}
