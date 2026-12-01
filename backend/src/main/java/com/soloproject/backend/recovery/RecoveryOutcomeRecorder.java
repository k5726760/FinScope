package com.soloproject.backend.recovery;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.outbox.ClaimedEvent;
import com.soloproject.backend.outbox.OutboxErrorCode;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.RecoveryOutcomeSink;
import com.soloproject.backend.outbox.RelayMetadata;
import com.soloproject.backend.outbox.StageFailure;
import com.soloproject.backend.outbox.StageOutcome;

/**
 * 복구 계보 이벤트의 처리 결과를 {@code outbox_recoveries}에 남긴다 (P5 5-8 M5·N1). relay 저장 트랜잭션 안에서만 실행된다.
 * <h2>계보 확인</h2>
 * 복구 행이 있고, 상태가 IN_PROGRESS이며, 활성 이벤트 = 이 이벤트, attempt·recovery_of·사용자가 메타데이터와 같을 때만 기록한다.
 * 하나라도 다르면 {@code RELAY_METADATA_INVALID:RECOVERY_LINEAGE_MISMATCH}로 저장 전체를 롤백한다(업무 변경·후속 이벤트 포함).
 * attempt만 같다고 오래된 이벤트의 결과를 반영하지 않는다.
 * <h2>결과 → 상태</h2>
 * <ul>
 *   <li>Reschedule: 활성 이벤트를 새 재예약 이벤트로.</li>
 *   <li>Completed + 다음 단계(CLASSIFY·ANOMALY, 변경 0건 포함): 활성 이벤트를 다음 단계 이벤트로. 최초 실패 단계면
 *       {@code root_recovered_at}(후속 단계가 실패해도 지우지 않는다).</li>
 *   <li>FORECAST Completed(스냅샷 저장): COMPLETED / SAVED. root가 FORECAST면 이때 {@code root_recovered_at}.</li>
 *   <li>FORECAST Skipped {@code PROFILE_REQUIRED}·{@code INSUFFICIENT_TRANSACTION_DATA}(Python 422 포함): COMPLETED /
 *       NOT_APPLICABLE — 저장 성공이 아니라 업무 선행 조건 미충족으로 끝남. root가 FORECAST면 {@code root_recovered_at}은 비어 있다.</li>
 *   <li>FORECAST Skipped {@code PIPELINE_PENDING}·Discarded(모든 사유): AWAITING_FORECAST(지금의 세 버전 기록). 근거 확인은 스윕.</li>
 *   <li>그 밖의 조합: 계보 불일치로 롤백.</li>
 * </ul>
 * 잠금: relay(⓪ 이벤트 행)·처리기(① users, ② 프로필)가 이미 잡았고 여기서는 ④ 복구 행만 잠근다.
 */
@Component
public class RecoveryOutcomeRecorder implements RecoveryOutcomeSink {

    static final Set<String> NOT_APPLICABLE = Set.of("PROFILE_REQUIRED", "INSUFFICIENT_TRANSACTION_DATA");
    static final Set<String> AWAIT_SKIPPED = Set.of("PIPELINE_PENDING");
    static final Set<String> AWAIT_DISCARDED = Set.of("VERSION_CHANGED", "PIPELINE_PENDING", "SNAPSHOT_NEWER");

    private final RecoveryRepository recoveries;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RecoveryOutcomeRecorder(RecoveryRepository recoveries, JdbcTemplate jdbc, Clock clock) {
        this.recoveries = recoveries;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public void record(ClaimedEvent event, RelayMetadata meta, StageOutcome outcome, UUID newEventId) {
        RelayMetadata.Recovery rec = meta.recovery();
        if (rec == null) {
            return;   // 복구 계보가 아닌 이벤트: 기록할 것 없음
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("recovery outcome must be recorded in the relay save transaction");
        }
        RecoveryRepository.Row r = recoveries.lock(rec.rootDeadEventId()).orElseThrow(() -> mismatch());
        if (r.userId() != event.userId() || !RecoveryRepository.IN_PROGRESS.equals(r.status())
                || !event.eventId().equals(r.activeEventId()) || r.attempt() != rec.attempt()
                || !rec.recoveryOf().equals(r.currentDeadEventId()) || r.currentStage() != event.eventType()) {
            throw mismatch();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int n = switch (outcome) {
            case StageOutcome.Reschedule ignored -> {
                requireNew(newEventId);
                yield recoveries.advance(r.rootEventId(), event.eventId(), newEventId, event.eventType(), null, now);
            }
            case StageOutcome.Completed c when event.eventType() != OutboxEventType.ForecastRequested -> {
                requireNew(newEventId);
                OutboxEventType next = event.eventType() == OutboxEventType.ClassificationRequested
                        ? OutboxEventType.AnomalyCheckRequested : OutboxEventType.ForecastRequested;
                Instant recovered = r.rootStage() == event.eventType() ? now : null;
                yield recoveries.advance(r.rootEventId(), event.eventId(), newEventId, next, recovered, now);
            }
            case StageOutcome.Completed c -> {
                if (r.rootStage() != OutboxEventType.ForecastRequested && r.rootRecoveredAt() == null) {
                    throw mismatch();   // 분석 root인데 분석 단계 복구 기록 없이 FORECAST까지 왔다
                }
                yield recoveries.completeFromActive(r.rootEventId(), event.eventId(), "SAVED", now, now);
            }
            case StageOutcome.Skipped s when event.eventType() == OutboxEventType.ForecastRequested
                    && NOT_APPLICABLE.contains(s.reason()) ->
                    notApplicable(r, event, now);
            case StageOutcome.Skipped s when event.eventType() == OutboxEventType.ForecastRequested
                    && AWAIT_SKIPPED.contains(s.reason()) -> awaiting(r, event, now);
            case StageOutcome.Discarded d when event.eventType() == OutboxEventType.ForecastRequested
                    && AWAIT_DISCARDED.contains(d.reason()) -> awaiting(r, event, now);
            default -> throw mismatch();
        };
        if (n != 1) {
            throw mismatch();
        }
    }

    private int notApplicable(RecoveryRepository.Row r, ClaimedEvent event, Instant now) {
        if (r.rootStage() != OutboxEventType.ForecastRequested && r.rootRecoveredAt() == null) {
            throw mismatch();
        }
        return recoveries.completeFromActive(r.rootEventId(), event.eventId(), "NOT_APPLICABLE", null, now);
    }

    /** 지금의 세 버전(처리기가 users·프로필을 잠근 상태)을 AWAITING 근거 기준으로 남긴다. 프로필이 없으면 NOT_APPLICABLE */
    private int awaiting(RecoveryRepository.Row r, ClaimedEvent event, Instant now) {
        List<long[]> v = jdbc.query("""
                SELECT u.ledger_version, u.analysis_version, p.version FROM users u
                  JOIN financial_profiles p ON p.user_id = u.id WHERE u.id = ?""",
                (rs, n) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, event.userId());
        if (v.isEmpty()) {
            return notApplicable(r, event, now);
        }
        long[] x = v.getFirst();
        return recoveries.awaitFromActive(r.rootEventId(), event.eventId(), x[0], x[1], x[2],
                now.plus(DeadEventRecoverySweep.AWAIT_FIRST_CHECK), now);
    }

    private static void requireNew(UUID newEventId) {
        if (newEventId == null) {
            throw mismatch();
        }
    }

    private static StageFailure mismatch() {
        return new StageFailure(OutboxErrorCode.RELAY_METADATA_INVALID, "RECOVERY_LINEAGE_MISMATCH");
    }
}
