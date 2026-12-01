package com.soloproject.backend.maintenance;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * PUBLISHED 이벤트 보존·정리 (P5 5-8 M11). {@code published_at} 기준 30일이 지난 PUBLISHED만 지운다.
 * PENDING·PROCESSING·DEAD는 지우지 않는다. 한 문장(자동 커밋)마다 최대 batch건: 후보를 MATERIALIZED CTE에서 고르고
 * ({@code FOR UPDATE SKIP LOCKED}, P2 결함처럼 LIMIT이 반복 평가되지 않게) DELETE에서 상태·시각을 다시 확인한다.
 * <h2>보호 (하나라도 해당하면 남긴다)</h2>
 * <ol>
 *   <li>복구 행의 활성 이벤트(FK도 NO ACTION으로 막는다)</li>
 *   <li>{@code _relay.recovery}가 있는 이벤트 중, 그 root가 <b>COMPLETED 복구 행으로 확인되지 않는</b> 것(진행 중·MANUAL·EXHAUSTED·
 *       계보 손상). root 문자열은 텍스트로만 비교해 잘못된 UUID가 있어도 문장이 실패하지 않고, 확인되지 않으면 보호한다.</li>
 *   <li>DEAD 이벤트가 {@code parent_event_id}·{@code rescheduled_from}으로 가리키는 이벤트(조사 근거. 복구는 DEAD 자신의
 *       payload만 쓰므로 그 위 조상은 필요하지 않다)</li>
 * </ol>
 * 안전 배치의 반복 방지 근거(28일)는 보존 기간(30일)보다 짧아 지워지지 않는다({@link MaintenanceProperties} 검증).
 * 같은 문장이라도 다른 트랜잭션이 커밋 직후에 바꾼 보호 조건까지 막는 것은 아니다: 활성 이벤트는 FK로, 나머지는 상태 전이가
 * 한 방향(완료 쪽)이라 지울 것이 줄어들 뿐이라는 점에 기댄다.
 */
@Component
public class OutboxRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxRetentionJob.class);

    static final String DELETE = """
            WITH c AS MATERIALIZED (
                SELECT e.id FROM outbox_events e
                 WHERE e.status = 'PUBLISHED' AND e.published_at <= ?
                   AND NOT EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.active_event_id = e.event_id)
                   AND ((e.payload -> '_relay' -> 'recovery') IS NULL
                        OR EXISTS (SELECT 1 FROM outbox_recoveries r WHERE r.status = 'COMPLETED' AND r.user_id = e.user_id
                                    AND r.root_event_id::text = e.payload -> '_relay' -> 'recovery' ->> 'root_dead_event_id'))
                   AND NOT EXISTS (SELECT 1 FROM outbox_events d WHERE d.status = 'DEAD' AND d.user_id = e.user_id
                                    AND (d.payload -> '_relay' ->> 'parent_event_id' = e.event_id::text
                                         OR d.payload -> '_relay' ->> 'rescheduled_from' = e.event_id::text))
                 ORDER BY e.id
                 LIMIT ?
                 FOR UPDATE OF e SKIP LOCKED)
            DELETE FROM outbox_events o USING c
             WHERE o.id = c.id AND o.status = 'PUBLISHED' AND o.published_at <= ?""";

    public record RunResult(int batches, int deleted, boolean failed) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OutboxRetentionJob(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public RunResult runOnce(Duration retention, int batchSize, int maxBatches, BooleanSupplier timeLeft) {
        Timestamp cutoff = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS).minus(retention));
        int batches = 0;
        int deleted = 0;
        boolean failed = false;
        try {
            while (batches < maxBatches && timeLeft.getAsBoolean()) {
                int n = jdbc.update(DELETE, cutoff, batchSize, cutoff);
                batches++;
                deleted += n;
                if (n < batchSize) {
                    break;
                }
            }
        } catch (DataAccessException e) {
            failed = true;
            log.warn("outbox retention stopped type={}", e.getClass().getSimpleName());
        }
        log.info("outbox retention batches={} deleted={} failed={}", batches, deleted, failed);
        return new RunResult(batches, deleted, failed);
    }

    /** 테스트용: 지금 기준 cutoff */
    Instant cutoff(Duration retention) {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).minus(retention);
    }
}
