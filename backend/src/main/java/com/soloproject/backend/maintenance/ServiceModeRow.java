package com.soloproject.backend.maintenance;

import java.time.Instant;

/** service_mode 단일 행(id = 1)의 값 (SCHEMA §12.5). {@code updatedBy}는 비상 해제 명령이면 null */
public record ServiceModeRow(boolean enabled, String message, Instant expectedEndAt, Long updatedBy, Instant updatedAt,
                             long version) {
}
