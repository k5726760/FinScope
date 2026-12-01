package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;

import tools.jackson.databind.JsonNode;

/**
 * {@link OutboxRelay} 전체 흐름 (테스트 전용 DB, 가짜 처리기). 메서드 반환값이 아니라 DB 상태(이벤트·처리기 흔적)로 확인한다.
 */
class OutboxRelayIntegrationTest extends OutboxTestSupport {

    private static final OutboxEventType CLS = OutboxEventType.ClassificationRequested;
    private static final OutboxEventType ANO = OutboxEventType.AnomalyCheckRequested;
    private static final OutboxEventType FC = OutboxEventType.ForecastRequested;

    private static StageOutcome.NextEvent nextAnomaly(Map<String, ?> payload) {
        return new StageOutcome.NextEvent(ANO, "TRANSACTION", 77, payload);
    }

    // ================================================================== 성공·Skipped·Discarded

    @Test
    void completedSavesResultRecordsNextStageAndPublishesInOneTransaction() {
        long u = user("ok@example.com");
        long id = event(u, CLS, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", List.of(5)));
        FakeHandler h = new FakeHandler(CLS);
        h.apply = (e, in, out) -> {
            marker("cls-result");
            return StageOutcome.completedWith(nextAnomaly(Map.of("trigger", "CLASSIFIED", "affected", List.of())));
        };

        OutboxRelay.TickResult r = relay(h).runOnce();

        assertThat(r.results()).containsExactly(OutboxRelay.Result.PUBLISHED);
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(markers()).isEqualTo(1);
        assertThat(h.readOnlyDuringPrepare).containsExactly(true);
        assertThat(h.txActiveDuringCall).containsExactly(false);   // HTTP 자리는 트랜잭션 밖
        Map<String, Object> next = jdbcTemplate.queryForMap(
                "SELECT event_type, aggregate_type, aggregate_id, status, payload::text AS p FROM outbox_events WHERE id <> ?", id);
        assertThat(next.get("event_type")).isEqualTo("AnomalyCheckRequested");
        assertThat(next.get("status")).isEqualTo("PENDING");
        JsonNode p = jsonMapper.readTree((String) next.get("p"));
        assertThat(p.get("trigger").asString()).isEqualTo("CLASSIFIED");
        assertThat(p.get("_relay").get("parent_event_id").asString()).isEqualTo(row(id).get("event_id").toString());
        assertThat(p.get("_relay").has("reschedule_count")).isFalse();
    }

    @Test
    void skippedAndDiscardedPublishWithoutNextEvents() {
        long u1 = user("skip@example.com");
        long u2 = user("discard@example.com");
        long a = event(u1, FC);
        long b = event(u2, FC);
        FakeHandler h = new FakeHandler(FC);
        h.apply = (e, in, out) -> e.id() == a ? new StageOutcome.Skipped("PROFILE_MISSING")
                : new StageOutcome.Discarded("PROFILE_VERSION_CHANGED");

        relay(h).runOnce();

        assertThat(status(a)).isEqualTo("PUBLISHED");
        assertThat(status(b)).isEqualTo("PUBLISHED");
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isEqualTo(2);
    }

    @Test
    void invalidNextStageAndNullOutcomeRollBackEverything() {
        long u = user("bad-next@example.com");
        long id = event(u, FC);
        FakeHandler h = new FakeHandler(FC);
        h.apply = (e, in, out) -> {
            marker("forecast");
            return StageOutcome.completedWith(nextAnomaly(Map.of()));   // FORECAST는 다음 단계가 없다
        };
        relay(h).runOnce();
        assertThat(markers()).isZero();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(lastError(id)).isEqualTo("UNEXPECTED_ERROR:INVALID_NEXT_STAGE");
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isEqualTo(1);
    }

    @Test
    void prepareRunsReadOnlyAndCannotWrite() {
        long u = user("ro@example.com");
        long id = event(u, CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.prepare = e -> {
            marker("prepare-write");   // 읽기 전용 트랜잭션: PostgreSQL이 거부(25006)
            return "x";
        };
        relay(h).runOnce();
        assertThat(markers()).isZero();
        assertThat(h.calls.get()).isZero();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(lastError(id)).isEqualTo("DB_ERROR:25006");
        assertThat(retryCount(id)).isEqualTo(1);
    }

    // ================================================================== 재예약 (Q6)

    @Test
    void rescheduleRecordsTheSameStageWithIncrementedCountAndPublishesAtomically() {
        long u = user("res@example.com");
        UUID root = UUID.randomUUID();
        UUID of = UUID.randomUUID();
        long id = event(u, CLS, Map.of("trigger", "CSV_IMPORTED", "import_id", 7,
                "_relay", Map.of("recovery", Map.of("root_dead_event_id", root.toString(), "recovery_of", of.toString(),
                        "attempt", 2))));
        FakeHandler h = new FakeHandler(CLS);
        h.apply = (e, in, out) -> new StageOutcome.Reschedule("LEDGER_VERSION_CHANGED");

        relay(h).runOnce();   // 한 번 polling: 원래 이벤트 → 재예약 1회. 새 이벤트도 같은 polling에서 처리된다

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, status, retry_count, event_id, payload::text AS p FROM outbox_events ORDER BY id");
        // 원래(0) + 재예약 1~5 = 6건, 마지막(5)이 다시 재예약을 요구하면 DEAD
        assertThat(rows).hasSize(6);
        for (int i = 0; i < 6; i++) {
            Map<String, Object> r = rows.get(i);
            JsonNode p = jsonMapper.readTree((String) r.get("p"));
            assertThat(p.get("trigger").asString()).isEqualTo("CSV_IMPORTED");
            assertThat(p.get("import_id").intValue()).isEqualTo(7);
            assertThat(p.get("_relay").get("recovery").get("root_dead_event_id").asString()).isEqualTo(root.toString());
            assertThat(p.get("_relay").get("recovery").get("attempt").intValue()).isEqualTo(2);
            if (i > 0) {
                assertThat(p.get("_relay").get("reschedule_count").intValue()).isEqualTo(i);
                assertThat(p.get("_relay").get("rescheduled_from").asString())
                        .isEqualTo(rows.get(i - 1).get("event_id").toString());
                assertThat(((Number) r.get("retry_count")).intValue()).isLessThanOrEqualTo(1);
            }
            assertThat(r.get("status")).isEqualTo(i < 5 ? "PUBLISHED" : "DEAD");
        }
        long last = ((Number) rows.get(5).get("id")).longValue();
        assertThat(lastError(last)).isEqualTo("VERSION_MISMATCH_LIMIT:LEDGER_VERSION_CHANGED");
        assertThat(retryCount(last)).isZero();   // D2: 재예약 한도 초과는 장애가 아니라 retry_count 그대로
        assertThat(id).isEqualTo(((Number) rows.get(0).get("id")).longValue());
    }

    @Test
    void invalidRelayMetadataIsDeadWithoutCallingTheHandler() {
        long u = user("meta@example.com");
        long id = event(u, CLS, Map.of("_relay", Map.of("reschedule_count", -1)));
        FakeHandler h = new FakeHandler(CLS);
        relay(h).runOnce();
        assertThat(h.prepares.get()).isZero();
        assertThat(status(id)).isEqualTo("DEAD");
        assertThat(lastError(id)).startsWith("RELAY_METADATA_INVALID:");
    }

    // ================================================================== 오류별 상태 전환

    @Test
    void transientFailureBacksOffAndPermanentFailureIsDeadImmediately() {
        long u1 = user("t1@example.com");
        long u2 = user("t2@example.com");
        long a = event(u1, CLS);
        long b = event(u2, CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            throw e.id() == a
                    ? new AnalyticsException.Unavailable(AnalyticsFailureKind.SERVER_ERROR, "/x", "r", 502, null)
                    : new AnalyticsException.Rejected(AnalyticsFailureKind.INVALID_REQUEST, "/x", "r", 400,
                            "INVALID_REQUEST", List.of());
        };
        relay(h).runOnce();

        assertThat(status(a)).isEqualTo("PENDING");
        assertThat(retryCount(a)).isEqualTo(1);
        assertThat(lastError(a)).isEqualTo("SERVER_ERROR:502");
        assertThat(ts(a, "next_retry_at")).isEqualTo(T0.plusSeconds(10));
        assertThat(status(b)).isEqualTo("DEAD");
        assertThat(retryCount(b)).isEqualTo(1);
        assertThat(lastError(b)).isEqualTo("INVALID_REQUEST:400");
        assertThat(h.applies.get()).isZero();
    }

    @Test
    void fiveRealFailuresEndInDeadWithBackoffBetweenThem() {
        long u = user("five@example.com");
        long id = event(u, CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            throw new AnalyticsException.Unavailable(AnalyticsFailureKind.TIMEOUT, "/x", "r", null, null);
        };
        OutboxRelay relay = relay(h);
        long[] waits = {10, 20, 40, 80};
        java.time.Instant t = T0;
        for (int i = 0; i < 4; i++) {
            relay.runOnce();
            assertThat(retryCount(id)).isEqualTo(i + 1);
            assertThat(ts(id, "next_retry_at")).isEqualTo(t.plusSeconds(waits[i]));
            clock.set(t.plusSeconds(waits[i]).minusMillis(1));
            assertThat(relay.runOnce().processed()).isZero();   // 재시도 시각 전에는 선점 안 함
            t = t.plusSeconds(waits[i]);
            clock.set(t);
        }
        relay.runOnce();
        assertThat(status(id)).isEqualTo("DEAD");
        assertThat(retryCount(id)).isEqualTo(5);
        assertThat(lastError(id)).isEqualTo("TIMEOUT");
        assertThat(h.calls.get()).isEqualTo(5);
    }

    @Test
    void circuitOpenWithoutHttpReleasesAndStopsThePoll() {
        long a = event(user("co1@example.com"), CLS);
        long b = event(user("co2@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            throw new AnalyticsException.CircuitOpen("/x", "r", null, null);
        };
        OutboxRelay.TickResult r = relay(h).runOnce();

        assertThat(r.stoppedByCircuit()).isTrue();
        assertThat(r.processed()).isEqualTo(1);
        assertThat(status(a)).isEqualTo("PENDING");
        assertThat(retryCount(a)).isZero();
        assertThat(lastError(a)).isEqualTo("CIRCUIT_OPEN");
        assertThat(ts(a, "next_retry_at")).isEqualTo(T0.plusMillis(31_234));
        assertThat(status(b)).isEqualTo("PENDING");      // 같은 polling에서 더 선점하지 않음
        assertThat(lastError(b)).isNull();
    }

    @Test
    void unknownExceptionsAreFailuresNotSuccessAndSensitiveTextIsNotStored() {
        long id = event(user("unk@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        String secret = "sensitive-detail-" + UUID.randomUUID();   // 가짜 민감 문구
        h.apply = (e, in, out) -> {
            marker("before-boom");
            throw new IllegalArgumentException(secret);
        };
        relay(h).runOnce();
        assertThat(markers()).isZero();   // 결과 저장 롤백
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(lastError(id)).isEqualTo("UNEXPECTED_ERROR:IllegalArgumentException").doesNotContain(secret);
    }

    // ================================================================== 선점 유효성·늦은 작업자

    @Test
    void leaseLostDuringCallMeansNoStateChangeAndNoDuplicateResult() {
        long id = event(user("lost@example.com"), CLS);
        FakeHandler slow = new FakeHandler(CLS);
        FakeHandler fast = new FakeHandler(CLS);
        OutboxRelay other = relay(fast);
        fast.apply = (e, in, out) -> {
            marker("fast");
            return StageOutcome.completedWith(nextAnomaly(Map.of("by", "fast")));
        };
        slow.call = (e, in, lease) -> {
            clock.set(T0.plusSeconds(130));     // 선점 만료
            assertThat(other.runOnce().processed()).isEqualTo(1);   // 다른 작업자가 다시 선점해 끝냄
            return "late";
        };
        slow.apply = (e, in, out) -> {
            marker("slow");
            return StageOutcome.completedWith(nextAnomaly(Map.of("by", "slow")));
        };

        OutboxRelay.TickResult r = relay(slow).runOnce();

        assertThat(r.results()).containsExactly(OutboxRelay.Result.LOST);
        assertThat(slow.applies.get()).isZero();                 // 저장 직전 연장이 LOST → apply까지 가지 않음
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(retryCount(id)).isEqualTo(1);                 // 재선점 1회만 반영, 늦은 작업자는 바꾸지 않음
        assertThat(markers()).isEqualTo(1);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'AnomalyCheckRequested'"))
                .isEqualTo(1);
    }

    @Test
    void leaseExpiringWhileWaitingInsideTheSaveTransactionRollsBackEverythingAndRecordsOneFailure() {
        long id = event(user("wait@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.apply = (e, in, out) -> {
            marker("result");
            clock.set(T0.plusSeconds(300));   // 저장 중 잠금 대기 등으로 선점 시간이 지남
            return StageOutcome.completedWith(nextAnomaly(Map.of()));
        };
        OutboxRelay.TickResult r = relay(h).runOnce();

        assertThat(r.results()).containsExactly(OutboxRelay.Result.FAILED);
        assertThat(markers()).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isEqualTo(1);   // 다음 이벤트도 롤백
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(lastError(id)).isEqualTo("LEASE_EXPIRED:at publish");
    }

    @Test
    void extendAtTheCapKeepsWorkingAndSavingJustBeforeTheCapSucceeds() {
        long id = event(user("ext@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        java.util.List<java.time.Instant> lockedUntil = new java.util.ArrayList<>();
        h.call = (e, in, lease) -> {
            for (int i = 1; i <= 8; i++) {
                clock.set(T0.plusSeconds(100L * i));
                lease.extend();   // 매번 now + 120초, 단 최초 선점 + 15분(900초)을 넘지 않음
                lockedUntil.add(ts(e.id(), "locked_until"));
            }
            clock.set(T0.plusSeconds(850));
            lease.extend();       // 상한까지 늘어난 유효 선점: 실패하지 않고 계속 (D1)
            clock.set(T0.plusSeconds(899));
            lease.extend();
            return "ok";
        };
        relay(h).runOnce();       // 저장 직전 연장도 통과, 899초에 저장

        assertThat(lockedUntil.get(0)).isEqualTo(T0.plusSeconds(220));
        assertThat(lockedUntil.get(7)).isEqualTo(T0.plusSeconds(900));
        assertThat(h.applies.get()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(retryCount(id)).isZero();
    }

    @Test
    void reachingTheCapExactlyIsLeaseCapExceededAndCountsOnce() {
        long id = event(user("cap-exact@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            for (int i = 1; i <= 8; i++) {
                clock.set(T0.plusSeconds(100L * i));
                lease.extend();
            }
            clock.set(T0.plusSeconds(900));   // 정확히 상한: 만료이고 상한에 닿음
            return "late";
        };
        relay(h).runOnce();
        assertThat(h.applies.get()).isZero();   // 저장 직전 연장에서 멈춤 → 저장 거부
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(lastError(id)).isEqualTo("LEASE_CAP_EXCEEDED");
    }

    @Test
    void savingWhenTheCapPassesDuringTheSaveIsRejectedAsCapExceeded() {
        long id = event(user("cap-save@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            for (int i = 1; i <= 8; i++) {
                clock.set(T0.plusSeconds(100L * i));
                lease.extend();
            }
            clock.set(T0.plusSeconds(899));
            return "ok";
        };
        h.apply = (e, in, out) -> {
            marker("result");
            clock.set(T0.plusSeconds(900));   // 저장 중 상한 시각이 됨
            return StageOutcome.completed();
        };
        relay(h).runOnce();
        assertThat(markers()).isZero();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(lastError(id)).isEqualTo("LEASE_CAP_EXCEEDED:at publish");
        assertThat(retryCount(id)).isEqualTo(1);
    }

    @Test
    void extendingAnAlreadyExpiredLeaseStopsTheWorkAndRecordsLeaseExpired() {
        long id = event(user("expired-ext@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            clock.set(T0.plusSeconds(120));   // locked_until == now → 만료
            lease.extend();
            return "unreachable";
        };
        relay(h).runOnce();
        assertThat(h.applies.get()).isZero();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(lastError(id)).isEqualTo("LEASE_EXPIRED:on extend");
        assertThat(retryCount(id)).isEqualTo(1);
    }

    @Test
    void failureRecordFailingLeavesProcessingForLeaseRecovery() {
        long id = event(user("ff@example.com"), CLS);
        FakeHandler h = new FakeHandler(CLS);
        h.call = (e, in, lease) -> {
            throw new AnalyticsException.Unavailable(AnalyticsFailureKind.TIMEOUT, "/x", "r", null, null);
        };
        OutboxRepository broken = new OutboxRepository(jdbcTemplate, jsonMapper, clock) {
            @Override
            public boolean recordFailure(ClaimedEvent e, OutboxFailurePolicy p, OutboxFailurePolicy.Fail f) {
                throw new IllegalStateException("db down");
            }
        };
        OutboxRelay relay = new OutboxRelay(broken, recorder, policy, props, List.of(h), transactionManager);
        assertThat(relay.runOnce().results()).containsExactly(OutboxRelay.Result.FAILURE_NOT_RECORDED);
        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(retryCount(id)).isZero();

        clock.set(T0.plusSeconds(120));   // 만료 → 정상 relay가 다시 선점, 실패 횟수 +1
        FakeHandler ok = new FakeHandler(CLS);
        relay(ok).runOnce();
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(retryCount(id)).isEqualTo(1);
    }

    @Test
    void deadOnReclaimNeverReachesTheHandler() {
        long id = event(user("dor@example.com"), CLS);
        jdbcTemplate.update("""
                UPDATE outbox_events SET status = 'PROCESSING', claim_token = ?, locked_until = ?, retry_count = 4
                 WHERE id = ?""", UUID.randomUUID(), java.sql.Timestamp.from(T0.minusSeconds(1)), id);
        FakeHandler h = new FakeHandler(CLS);
        OutboxRelay.TickResult r = relay(h).runOnce();
        assertThat(r.deadOnReclaim()).isEqualTo(1);
        assertThat(h.prepares.get()).isZero();
        assertThat(status(id)).isEqualTo("DEAD");
        assertThat(lastError(id)).isEqualTo("LEASE_EXPIRED_LIMIT");
    }

    // ================================================================== polling 단위·처리기 등록

    @Test
    void oneTickProcessesAtMostTenEventsAndClaimsEachRightBeforeProcessing() {
        for (int i = 0; i < 12; i++) {
            event(user("tick" + i + "@example.com"), CLS);
        }
        FakeHandler h = new FakeHandler(CLS);
        h.prepare = e -> {
            // 처리 중인 것 말고는 PROCESSING이 없다 (한꺼번에 선점하지 않음)
            assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status = 'PROCESSING'")).isEqualTo(1);
            return "x";
        };
        OutboxRelay relay = relay(h);
        assertThat(relay.runOnce().processed()).isEqualTo(10);
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE status = 'PENDING'")).isEqualTo(2);
        assertThat(relay.runOnce().processed()).isEqualTo(2);
        assertThat(relay.runOnce().processed()).isZero();
    }

    @Test
    void unsupportedTypesAreNeverClaimedAndDoNotBlockSupportedOnes() {
        long u = user("mix@example.com");
        long fc = event(u, FC);
        long cls = event(u, CLS);
        Map<String, Object> before = row(fc);
        relay(new FakeHandler(CLS)).runOnce();
        assertThat(status(cls)).isEqualTo("PUBLISHED");
        assertThat(row(fc)).isEqualTo(before);

        assertThat(relay().runOnce().processed()).isZero();   // 처리기 없음: 아무것도 선점하지 않음
        assertThat(row(fc)).isEqualTo(before);
    }

    @Test
    void duplicateHandlersForOneTypeAreRejected() {
        assertThatThrownBy(() -> relay(new FakeHandler(CLS), new FakeHandler(CLS)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("duplicate");
    }

    @Test
    void relayRefusesToRunInsideATransaction() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> relay(new FakeHandler(CLS)).runOnce()))
                .isInstanceOf(IllegalStateException.class);
    }
}
