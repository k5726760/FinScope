package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.RelayMetadata;
import com.soloproject.backend.recovery.RecoveryPolicy;
import com.soloproject.backend.recovery.RecoveryRepository;

/**
 * DEAD 복구 파이프라인 (P5 5-8): 실제 실패 단계부터 재개, 원래 단계 복구와 후속 완료의 구분, root당 3회·1/6/24시간, 정책 보류·수동,
 * 계보 불일치 롤백, 재예약 승계. DEAD는 relay의 실제 실패 정책으로 만든다(기존 DEAD 소급 사례만 직접 넣는다).
 */
class RecoveryPipelineIntegrationTest extends RecoveryTestSupport {

    private long firstFood(long u) {
        return jdbcTemplate.queryForObject("SELECT min(id) FROM transactions WHERE user_id = ?", Long.class, u);
    }

    @Test
    void aClassifyDeadIsRecoveredFromClassifyAndCompletesWithASavedForecast() {
        long u = analysedUser("r1@example.com");
        long e0 = classifyEvent(u, firstFood(u));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        runUntilDead(relay, e0);
        Instant deadAt = deadAt(e0);
        assertThat(deadAt).isEqualTo(clock.instant());                           // 실제 DEAD 전환 시각
        assertThat(lastError(e0)).isEqualTo("SERVER_ERROR:500");
        assertThat(integrity.state(u).analysisUnresolved()).isTrue();             // 아직 스윕 전인 DEAD도 미해결

        assertThat(sweepOnce().discovered()).isEqualTo(1);
        UUID root = eventId(e0);
        RecoveryRepository.Row w = row(root);
        assertThat(w.status()).isEqualTo("WAITING");
        assertThat(w.attempt()).isZero();
        assertThat(w.failedAtSource()).isEqualTo("RECORDED");
        assertThat(w.failedAt()).isEqualTo(deadAt);
        assertThat(w.nextAttemptAt()).isEqualTo(deadAt.plus(Duration.ofHours(1)));

        clock.set(deadAt.plus(Duration.ofHours(1)).minusNanos(1000));            // 1시간 − 1µs: 아직
        assertThat(sweepOnce().started()).isZero();
        clock.set(deadAt.plus(Duration.ofHours(1)));                             // 정확히 1시간
        assertThat(sweepOnce().started()).isEqualTo(1);
        List<Long> c = chain(root);
        assertThat(c).hasSize(1);
        assertThat(jdbcTemplate.queryForObject("SELECT event_type FROM outbox_events WHERE id = ?", String.class,
                c.getFirst())).isEqualTo("ClassificationRequested");                // 실패한 단계부터
        assertThat(RelayMetadata.businessFields(payload(c.getFirst()))).isEqualTo(RelayMetadata.businessFields(payload(e0)));
        assertThat(payload(c.getFirst()).get("_relay").get("recovery").get("attempt").intValue()).isEqualTo(1);
        assertThat(payload(c.getFirst()).get("_relay").get("recovery").get("recovery_of").asString())
                .isEqualTo(root.toString());
        RecoveryRepository.Row ip = row(root);
        assertThat(ip.status()).isEqualTo("IN_PROGRESS");
        assertThat(ip.attempt()).isEqualTo(1);
        assertThat(ip.activeEventId()).isEqualTo(eventId(c.getFirst()));
        assertThat(integrity.state(u).analysisUnresolved()).isTrue();             // 진행 중인 CLASSIFY

        sw.failClassify = false;
        drainAll(relay);
        RecoveryRepository.Row done = row(root);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(done.forecastResult()).isEqualTo("SAVED");
        assertThat(done.rootRecoveredAt()).isNotNull();
        assertThat(done.activeEventId()).isNull();
        assertThat(chain(root)).hasSize(3);                                      // CLASSIFY → ANOMALY → FORECAST
        assertThat(count("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?", u)).isEqualTo(1);
        assertThat(integrity.state(u)).isEqualTo(com.soloproject.backend.recovery.AnalysisIntegrityReader.State.OK);

        int events = count("SELECT count(*) FROM outbox_events");
        clock.advance(Duration.ofDays(2));
        sweepOnce();
        sweepOnce();
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);   // 다시 복구하지 않는다
        assertThat(row(root).status()).isEqualTo("COMPLETED");
    }

    @Test
    void aDownstreamAnomalyFailureKeepsTheRootAndResumesFromAnomalyAfterSixHours() {
        long u = analysedUser("r2@example.com");
        long e0 = classifyEvent(u, firstFood(u));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        sw.failClassify = false;
        sw.failAnomaly = true;
        relay.runOnce();                                                          // 복구 CLASSIFY 성공 → ANOMALY 생성
        long anomaly = chain(root).get(1);
        assertThat(row(root).rootRecoveredAt()).isNotNull();
        assertThat(row(root).currentStage()).isEqualTo(OutboxEventType.AnomalyCheckRequested);
        runUntilDead(relay, anomaly);
        Instant anomalyDead = deadAt(anomaly);

        sweepOnce();
        RecoveryRepository.Row w = row(root);
        assertThat(count("SELECT count(*) FROM outbox_recoveries")).isEqualTo(1);   // 새 root를 만들지 않는다
        assertThat(w.status()).isEqualTo("WAITING");
        assertThat(w.attempt()).isEqualTo(1);
        assertThat(w.currentStage()).isEqualTo(OutboxEventType.AnomalyCheckRequested);
        assertThat(w.currentDeadEventId()).isEqualTo(eventId(anomaly));
        assertThat(w.rootRecoveredAt()).isNotNull();                              // 원래 단계 복구 기록은 지우지 않는다
        assertThat(w.nextAttemptAt()).isEqualTo(anomalyDead.plus(Duration.ofHours(6)));
        assertThat(integrity.state(u).analysisUnresolved()).isTrue();             // 후속 ANOMALY 실패도 미해결

        clock.set(anomalyDead.plus(Duration.ofHours(6)).minusNanos(1000));
        assertThat(sweepOnce().started()).isZero();
        clock.set(anomalyDead.plus(Duration.ofHours(6)));
        assertThat(sweepOnce().started()).isEqualTo(1);
        long resumed = chain(root).getLast();
        assertThat(jdbcTemplate.queryForObject("SELECT event_type FROM outbox_events WHERE id = ?", String.class, resumed))
                .isEqualTo("AnomalyCheckRequested");                              // ANOMALY부터 (CLASSIFY 아님)
        assertThat(payload(resumed).get("_relay").get("recovery").get("attempt").intValue()).isEqualTo(2);
        sw.failAnomaly = false;
        drainAll(relay);
        assertThat(row(root).status()).isEqualTo("COMPLETED");
        assertThat(row(root).forecastResult()).isEqualTo("SAVED");
        assertThat(row(root).attempt()).isEqualTo(2);
    }

    @Test
    void threeFailedRecoveriesExhaustTheRootWithTheTwentyFourHourDelayAndNothingMoreIsCreated() {
        long u = analysedUser("r3@example.com");
        long e0 = classifyEvent(u, firstFood(u));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        Duration[] expected = {Duration.ofHours(6), Duration.ofHours(24)};
        for (int attempt = 1; attempt <= 3; attempt++) {
            clock.set(row(root).nextAttemptAt());
            assertThat(sweepOnce().started()).isEqualTo(1);
            long ev = chain(root).getLast();
            runUntilDead(relay, ev);
            sweepOnce();
            RecoveryRepository.Row r = row(root);
            if (attempt < 3) {
                assertThat(r.status()).isEqualTo("WAITING");
                assertThat(r.nextAttemptAt()).isEqualTo(deadAt(ev).plus(expected[attempt - 1]));
                clock.set(r.nextAttemptAt().minusNanos(1000));
                assertThat(sweepOnce().started()).isZero();
            } else {
                assertThat(r.status()).isEqualTo("EXHAUSTED");
                assertThat(r.holdReason()).isEqualTo("ATTEMPTS_EXHAUSTED");
                assertThat(r.attempt()).isEqualTo(3);
            }
        }
        int events = count("SELECT count(*) FROM outbox_events");
        clock.advance(Duration.ofDays(10));
        sweepOnce();
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);
        assertThat(integrity.state(u).analysisUnresolved()).isTrue();             // 한도 소진은 미해결로 남는다
    }

    @Test
    void aForecastRootThatEndsWithoutEnoughDataIsNotApplicableAndNotRecordedAsASave() {
        long u = analysedUser("r4@example.com");
        long f0 = forecastEvent(u);
        OutboxRelay relay = fullRelay();
        sw.failForecast = true;
        runUntilDead(relay, f0);
        UUID root = eventId(f0);
        assertThat(integrity.state(u).forecastRefreshFailed()).isTrue();         // FORECAST만 실패
        assertThat(integrity.state(u).analysisUnresolved()).isFalse();
        sweepOnce();
        jdbcTemplate.update("DELETE FROM import_batches WHERE user_id = ?", u);  // 이제 관측 기간 없음
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        sw.failForecast = false;
        drainAll(relay);
        RecoveryRepository.Row r = row(root);
        assertThat(r.status()).isEqualTo("COMPLETED");
        assertThat(r.forecastResult()).isEqualTo("NOT_APPLICABLE");
        assertThat(r.rootRecoveredAt()).isNull();                                // 저장 성공이 아니다
        assertThat(count("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?", u)).isZero();
    }

    @Test
    void unauthorizedIsManualAndMissingSettingsOrAnOpenCircuitHoldWithoutUsingAnAttempt() {
        long a = analysedUser("r5a@example.com");
        long ea = classifyEvent(a, firstFood(a));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        sw.failure = () -> new AnalyticsException.Rejected(AnalyticsFailureKind.UNAUTHORIZED, "/internal/v1/x", "r", 401,
                "UNAUTHORIZED", List.of());
        runUntilDead(relay, ea);                                                  // relay의 기존 401 일반 재시도 5회
        assertThat(lastError(ea)).startsWith("UNAUTHORIZED");
        sweepOnce();
        RecoveryRepository.Row m = row(eventId(ea));
        assertThat(m.status()).isEqualTo("MANUAL");
        assertThat(m.holdReason()).isEqualTo("UNAUTHORIZED");
        int events = count("SELECT count(*) FROM outbox_events");
        clock.advance(Duration.ofDays(2));
        sweepOnce();
        assertThat(count("SELECT count(*) FROM outbox_events")).isEqualTo(events);

        long b = analysedUser("r5b@example.com");
        long eb = classifyEvent(b, firstFood(b));
        sw.failure = () -> new AnalyticsException.Usage(AnalyticsException.UsageReason.NOT_CONFIGURED, "/internal/v1/x",
                "r", "missing");
        runUntilDead(relay, eb);
        sweepOnce();
        UUID root = eventId(eb);
        clock.set(row(root).nextAttemptAt());
        ctx = new RecoveryPolicy.Context(false, false);                           // 설정 미충족
        assertThat(sweepOnce().held()).isEqualTo(1);
        assertThat(row(root).attempt()).isZero();
        assertThat(row(root).nextAttemptAt()).isEqualTo(clock.instant().plus(RecoveryPolicy.HOLD_DELAY));
        clock.set(row(root).nextAttemptAt());
        ctx = new RecoveryPolicy.Context(true, true);                             // 서킷 OPEN
        assertThat(sweepOnce().held()).isEqualTo(1);
        assertThat(row(root).attempt()).isZero();
        clock.set(row(root).nextAttemptAt());
        ctx = new RecoveryPolicy.Context(true, false);
        assertThat(sweepOnce().started()).isEqualTo(1);
        assertThat(row(root).attempt()).isEqualTo(1);
    }

    @Test
    void aDeadRowFromBeforeV5UsesTheFirstDiscoveryTimeInsteadOfGuessing() {
        long u = analysedUser("r6@example.com");
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    retry_count, last_error, created_at, next_retry_at)
                VALUES (?, 'TRANSACTION', 1, ?, 'AnomalyCheckRequested', '{"trigger":"USER_OVERRIDE","transaction_ids":[],
                    "affected":[]}', 'DEAD', 5, 'TIMEOUT', TIMESTAMPTZ '2026-01-01 00:00:00+09',
                    TIMESTAMPTZ '2026-01-02 00:00:00+09')""", id, u);   // V5 전 DEAD (dead_at 없음) fixture
        sweepOnce();
        RecoveryRepository.Row r = row(id);
        assertThat(r.failedAtSource()).isEqualTo("DISCOVERED");
        assertThat(r.failedAt()).isEqualTo(clock.instant());
        assertThat(r.nextAttemptAt()).isEqualTo(clock.instant().plus(Duration.ofHours(1)));
        assertThat(r.rootStage()).isEqualTo(OutboxEventType.AnomalyCheckRequested);
    }

    @Test
    void aLineageMismatchRollsBackTheWholeSaveAndTheRootBecomesManual() {
        long u = analysedUser("r7@example.com");
        long e0 = classifyEvent(u, firstFood(u));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        jdbcTemplate.update("UPDATE outbox_recoveries SET attempt = 2 WHERE root_event_id = ?", root);   // 계보 손상 fixture
        String txBefore = jdbcTemplate.queryForList("SELECT * FROM transactions WHERE user_id = ? ORDER BY id", u)
                .toString();
        long ledgerBefore = ledger(u);
        sw.failClassify = false;
        relay.runOnce();
        long rec = chain(root).getFirst();
        assertThat(status(rec)).isEqualTo("DEAD");
        assertThat(lastError(rec)).isEqualTo("RELAY_METADATA_INVALID:RECOVERY_LINEAGE_MISMATCH");
        assertThat(jdbcTemplate.queryForList("SELECT * FROM transactions WHERE user_id = ? ORDER BY id", u).toString())
                .isEqualTo(txBefore);                                             // 업무 변경도 롤백
        assertThat(ledger(u)).isEqualTo(ledgerBefore);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'")).isZero();
        sweepOnce();
        RecoveryRepository.Row r = row(root);
        assertThat(r.status()).isEqualTo("MANUAL");
        assertThat(r.holdReason()).isEqualTo("RECOVERY_LINEAGE_MISMATCH");
        assertThat(r.activeEventId()).isNull();
    }

    @Test
    void aRescheduleDuringRecoveryMovesTheActiveEventAndTheChainStillCompletes() {
        long u = analysedUser("r8@example.com");
        long e0 = classifyEvent(u, firstFood(u));
        OutboxRelay relay = fullRelay();
        sw.failClassify = true;
        runUntilDead(relay, e0);
        UUID root = eventId(e0);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        sw.failClassify = false;
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
        sw.beforeCall = stage -> {
            if ("classify".equals(stage) && once.compareAndSet(false, true)) {
                jdbcTemplate.update("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = ?", u);
            }
        };
        drainAll(relay);
        List<Long> c = chain(root);
        assertThat(jdbcTemplate.queryForList("SELECT event_type FROM outbox_events WHERE id = ANY(?) ORDER BY id",
                String.class, (Object) c.toArray(new Long[0]))).containsExactly("ClassificationRequested",
                "ClassificationRequested", "AnomalyCheckRequested", "ForecastRequested");   // 재예약 1회
        assertThat(payload(c.get(1)).get("_relay").get("rescheduled_from").asString()).isEqualTo(eventId(c.get(0))
                .toString());
        assertThat(row(root).status()).isEqualTo("COMPLETED");                   // 활성 이벤트가 재예약 이벤트로 옮겨졌다
    }
}
