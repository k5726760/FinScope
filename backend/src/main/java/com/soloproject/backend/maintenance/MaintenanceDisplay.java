package com.soloproject.backend.maintenance;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import com.soloproject.backend.global.config.TimeConfig;

/** 응답 시각 표시: KST 초 단위 (API §1.2, 공지와 같다) */
final class MaintenanceDisplay {

    private MaintenanceDisplay() {
    }

    static OffsetDateTime time(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }
}
