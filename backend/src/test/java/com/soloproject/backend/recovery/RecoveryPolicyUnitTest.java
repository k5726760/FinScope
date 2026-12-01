package com.soloproject.backend.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxErrorCode;

/** 자동 복구 판정 (P5 5-8 M2·M4), Spring 없음 */
class RecoveryPolicyUnitTest {

    private static final RecoveryPolicy.Context OK = new RecoveryPolicy.Context(true, false);

    @Test
    void everyStoredErrorCodeHasADecisionAndOnlyTheApprovedOnesAreAutomatic() {
        Set<OutboxErrorCode> auto = EnumSet.of(OutboxErrorCode.CONNECTION_FAILURE, OutboxErrorCode.TIMEOUT,
                OutboxErrorCode.SERVER_ERROR, OutboxErrorCode.DB_ERROR, OutboxErrorCode.VERSION_MISMATCH_LIMIT,
                OutboxErrorCode.LEASE_EXPIRED, OutboxErrorCode.LEASE_CAP_EXCEEDED, OutboxErrorCode.LEASE_EXPIRED_LIMIT,
                OutboxErrorCode.USAGE_NOT_CONFIGURED, OutboxErrorCode.CIRCUIT_OPEN);
        for (OutboxErrorCode c : OutboxErrorCode.values()) {
            RecoveryPolicy.Decision d = RecoveryPolicy.classify(c.name() + ":meta");
            assertThat(d.kind()).as(c.name()).isEqualTo(auto.contains(c) ? RecoveryPolicy.Kind.AUTO
                    : RecoveryPolicy.Kind.MANUAL);
            if (d.kind() == RecoveryPolicy.Kind.MANUAL) {
                assertThat(d.reason()).isEqualTo(c.name());
            }
        }
        // 기존 autoRecoverable 값은 그대로이고, 401만 5-8 정책이 추가로 MANUAL로 바꾼다
        assertThat(OutboxErrorCode.UNAUTHORIZED.autoRecoverable()).isTrue();
        assertThat(RecoveryPolicy.classify("UNAUTHORIZED:401").kind()).isEqualTo(RecoveryPolicy.Kind.MANUAL);
        assertThat(RecoveryPolicy.classify("WHAT_IS_THIS").reason()).isEqualTo("UNKNOWN_ERROR_CODE");
        assertThat(RecoveryPolicy.classify(null).kind()).isEqualTo(RecoveryPolicy.Kind.MANUAL);
        assertThat(RecoveryPolicy.classify("").kind()).isEqualTo(RecoveryPolicy.Kind.MANUAL);
    }

    @Test
    void missingSettingsAndAnOpenCircuitHoldWithoutBecomingManual() {
        RecoveryPolicy.Context noConfig = new RecoveryPolicy.Context(false, false);
        RecoveryPolicy.Context open = new RecoveryPolicy.Context(true, true);
        assertThat(RecoveryPolicy.evaluate("USAGE_NOT_CONFIGURED", noConfig))
                .isEqualTo(new RecoveryPolicy.Decision(RecoveryPolicy.Kind.HOLD, "NOT_CONFIGURED"));
        assertThat(RecoveryPolicy.evaluate("USAGE_NOT_CONFIGURED", OK).kind()).isEqualTo(RecoveryPolicy.Kind.AUTO);
        assertThat(RecoveryPolicy.evaluate("SERVER_ERROR:503", noConfig).kind()).isEqualTo(RecoveryPolicy.Kind.AUTO);
        assertThat(RecoveryPolicy.evaluate("SERVER_ERROR:503", open))
                .isEqualTo(new RecoveryPolicy.Decision(RecoveryPolicy.Kind.HOLD, "CIRCUIT_OPEN"));
        assertThat(RecoveryPolicy.evaluate("UNAUTHORIZED:401", OK).kind()).isEqualTo(RecoveryPolicy.Kind.MANUAL);
        assertThat(RecoveryPolicy.evaluate("PAYLOAD_INVALID:CLASSIFY x", open).kind())
                .isEqualTo(RecoveryPolicy.Kind.MANUAL);   // 서킷과 무관하게 수동
    }

    @Test
    void delaysAreOneSixAndTwentyFourHoursWithAtMostThreeAttempts() {
        Instant t = Instant.parse("2026-11-27T00:00:00Z");
        assertThat(RecoveryPolicy.nextAttemptAt(0, t)).isEqualTo(t.plus(Duration.ofHours(1)));
        assertThat(RecoveryPolicy.nextAttemptAt(1, t)).isEqualTo(t.plus(Duration.ofHours(6)));
        assertThat(RecoveryPolicy.nextAttemptAt(2, t)).isEqualTo(t.plus(Duration.ofHours(24)));
        assertThatThrownBy(() -> RecoveryPolicy.nextAttemptAt(3, t)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecoveryPolicy.nextAttemptAt(-1, t)).isInstanceOf(IllegalArgumentException.class);
        assertThat(RecoveryPolicy.MAX_ATTEMPTS).isEqualTo(3)
                .isEqualTo(com.soloproject.backend.outbox.RelayMetadata.MAX_RECOVERY_ATTEMPTS);
    }
}
