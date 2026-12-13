package com.soloproject.backend.maintenance;

import java.time.Instant;

/** maintenance_windows 한 행 (SCHEMA §12.5) */
record MaintenanceWindowRow(long id, String title, String body, Instant scheduledStartAt, Instant scheduledEndAt, String status,
                            Long createdBy, Long updatedBy, Instant createdAt, Instant updatedAt, long version) {

    static final String SCHEDULED = "SCHEDULED";
    static final String CANCELLED = "CANCELLED";

    boolean cancelled() {
        return CANCELLED.equals(status);
    }
}
