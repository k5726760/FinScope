package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import com.soloproject.backend.maintenance.MaintenanceProperties;
import com.soloproject.backend.maintenance.MaintenanceScheduler;
import com.soloproject.backend.recovery.RecoveryOutcomeRecorder;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * 운영 구성 (P5 5-8): relay 빈은 실제 복구 기록기를 받고(no-op 아님), 유지보수 자동 실행은 기본으로 꺼져 있다(test 프로필 +
 * 기본값 false). relay 자동 실행 기본값도 그대로 꺼져 있다.
 */
class RecoveryWiringConfigTest extends PostgresIntegrationTest {

    @Autowired private OutboxRelay relay;
    @Autowired private ApplicationContext context;
    @Autowired private MaintenanceProperties maintenance;
    @Autowired private OutboxProperties outbox;

    @Test
    void theProductionRelayRecordsRecoveryOutcomesAndMaintenanceIsOffByDefault() {
        assertThat(relay.recoverySink()).isInstanceOf(RecoveryOutcomeRecorder.class).isNotSameAs(RecoveryOutcomeSink.NONE);
        assertThat(context.getBeansOfType(MaintenanceScheduler.class)).isEmpty();
        assertThat(maintenance.enabled()).isFalse();
        assertThat(outbox.enabled()).isFalse();
        assertThat(new MaintenanceProperties(false, java.time.Duration.ofMinutes(5), 16,
                new MaintenanceProperties.Recovery(java.time.Duration.ofMinutes(10), 500, 100, 500),
                new MaintenanceProperties.Safety(2000, 500, 200, 500), new MaintenanceProperties.Idempotency(1000, 100),
                new MaintenanceProperties.Uploads(10000),
                new MaintenanceProperties.Published(java.time.Duration.ofDays(30), 1000, 50),
                new MaintenanceProperties.Snapshots(1000)).enabled()).isFalse();
    }
}
