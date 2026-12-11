package com.soloproject.backend.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.soloproject.backend.global.db.AdvisoryLockKeys;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * outbox_events 선점·연장·완료·실패 SQL (SCHEMA §7, SPEC §3.C, P5 K1·K2·K3·K9). JPA 없이 JDBC만 쓴다.
 * <ul>
 *   <li>모든 메서드는 호출자의 트랜잭션 안에서만 실행된다(MANDATORY). 선점·실패·반납은 짧은 트랜잭션으로 바로 커밋한다.</li>
 *   <li>시각은 앱 {@link Clock}(마이크로초)이고, 잠금(advisory·행)을 얻은 <b>뒤에</b> 읽는다. 기다리는 동안 지난 시각을 쓰지 않는다.</li>
 *   <li>선점 유효: {@code locked_until > now}, 만료: {@code locked_until <= now}. 모든 경로가 같은 경계를 쓴다.</li>
 *   <li>상태를 바꾸는 문장은 모두 {@code claim_token}(과 status) 조건을 건다. 토큰이 다르면 아무것도 바꾸지 않는다.</li>
 * </ul>
 */
@Repository
public class OutboxRepository {

    /**
     * 선점 트랜잭션을 줄 세우는 전역 advisory lock 키 ("outbox relay claim"). 모든 advisory 키는 {@link AdvisoryLockKeys}에 모여 있고
     * 서로 다른 값인지 단위 테스트로 확인한다(PX X7, AGENTS §2). 값은 P5 그대로다. 트랜잭션 잠금이라 선점 커밋과 함께 풀리며
     * HTTP·저장까지 쥐지 않는다.
     */
    public static final long CLAIM_LOCK_KEY = AdvisoryLockKeys.OUTBOX_CLAIM;   // "P5RELAY"

    /** 선점 결과 */
    public sealed interface ClaimResult permits Claimed, DeadOnReclaim, Empty {
    }

    public record Claimed(ClaimedEvent event) implements ClaimResult {
    }

    /** 만료된 선점을 다시 가져오며 실패 한도에 닿아 DEAD로 바꿨다 (처리기에 넘기지 않음) */
    public record DeadOnReclaim(long id, UUID eventId, int retryCount) implements ClaimResult {
    }

    public record Empty() implements ClaimResult {
    }

    /** 이 토큰의 소유 상태 (잠금을 얻은 뒤 현재 시각으로 판단) */
    public enum Ownership {
        /** 같은 토큰, PROCESSING, locked_until &gt; now */
        VALID,
        /** 같은 토큰, PROCESSING이지만 locked_until &lt;= now (아직 아무도 다시 선점하지 않음) */
        EXPIRED,
        /** 토큰이 다르거나 PROCESSING이 아님 (다른 작업자가 가져갔거나 이미 끝남) */
        LOST
    }

    public enum ExtendResult { EXTENDED, EXPIRED, LOST, CAP_REACHED }

    private record Row(String status, UUID token, Instant lockedUntil, int retryCount) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OutboxRepository(JdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    // ================================================================== ① 선점 (K1·K2·K9)

    /**
     * 처리할 이벤트 하나를 선점한다. 한꺼번에 여러 건을 선점하지 않는다.
     * <ol>
     *   <li>전역 advisory lock을 얻는다(선점 트랜잭션끼리 하나씩). 앞 작업자가 커밋한 PROCESSING을 다음 작업자가 반드시 본다.</li>
     *   <li>잠금을 얻은 뒤의 현재 시각으로, 지원하는 종류 중 "PENDING이고 재시도 시각이 됨" 또는 "PROCESSING인데 만료됨"이면서
     *       같은 사용자의 유효한 PROCESSING이 없는 가장 작은 id를 {@code FOR UPDATE SKIP LOCKED}로 고른다.</li>
     *   <li>만료된 PROCESSING이면 retry_count +1. 한도에 닿으면 처리하지 않고 DEAD(LEASE_EXPIRED_LIMIT).</li>
     *   <li>새 claim_token과 locked_until(now + lease)을 쓴다. 호출자가 바로 커밋한다.</li>
     * </ol>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ClaimResult claim(Collection<OutboxEventType> supported, Duration lease, int maxFailures) {
        if (supported.isEmpty()) {
            return new Empty();
        }
        jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?)) l", Integer.class, CLAIM_LOCK_KEY);
        Instant now = now();
        Timestamp ts = Timestamp.from(now);
        String types = String.join(", ", supported.stream().map(t -> "'" + t.name() + "'").toList());
        List<Object[]> candidate = jdbc.query("""
                SELECT o.id, o.status, o.retry_count FROM outbox_events o
                 WHERE o.event_type IN (%s)
                   AND ((o.status = 'PENDING' AND o.next_retry_at <= ?)
                        OR (o.status = 'PROCESSING' AND o.locked_until <= ?))
                   AND NOT EXISTS (SELECT 1 FROM outbox_events p
                                    WHERE p.user_id = o.user_id AND p.status = 'PROCESSING' AND p.locked_until > ?)
                 ORDER BY o.id
                 LIMIT 1
                 FOR UPDATE OF o SKIP LOCKED
                """.formatted(types), (rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getInt(3)},
                ts, ts, ts);
        if (candidate.isEmpty()) {
            return new Empty();
        }
        long id = (Long) candidate.getFirst()[0];
        boolean reclaim = "PROCESSING".equals(candidate.getFirst()[1]);
        int retryCount = (Integer) candidate.getFirst()[2];

        if (reclaim && retryCount + 1 >= maxFailures) {
            jdbc.update("""
                    UPDATE outbox_events
                       SET status = 'DEAD', retry_count = retry_count + 1, last_error = ?,
                           claim_token = NULL, locked_until = NULL, dead_at = ?
                     WHERE id = ? AND status = 'PROCESSING' AND locked_until <= ?
                    """, OutboxErrorCode.LEASE_EXPIRED_LIMIT.name(), ts, id, ts);   // dead_at: 5-8 V5
            UUID eventId = jdbc.queryForObject("SELECT event_id FROM outbox_events WHERE id = ?", UUID.class, id);
            return new DeadOnReclaim(id, eventId, retryCount + 1);
        }
        UUID token = UUID.randomUUID();
        Instant lockedUntil = now.plus(lease);
        List<ClaimedEvent> claimed = jdbc.query("""
                UPDATE outbox_events
                   SET status = 'PROCESSING', claim_token = ?, locked_until = ?,
                       retry_count = retry_count + ?,
                       last_error = CASE WHEN ? THEN ? ELSE last_error END
                 WHERE id = ?
                   AND ((status = 'PENDING' AND next_retry_at <= ?) OR (status = 'PROCESSING' AND locked_until <= ?))
                RETURNING id, event_id, user_id, aggregate_type, aggregate_id, event_type, payload::text AS payload,
                          retry_count, created_at
                """, (rs, n) -> event(rs, token, now, lockedUntil, reclaim),
                token, Timestamp.from(lockedUntil), reclaim ? 1 : 0, reclaim, OutboxErrorCode.LEASE_EXPIRED.name(), id,
                ts, ts);
        if (claimed.isEmpty()) {
            return new Empty();   // FOR UPDATE로 잡은 행이라 생기지 않는다
        }
        return new Claimed(claimed.getFirst());
    }

    // ================================================================== ② 연장 (K3·N9)

    /**
     * 선점을 연장한다: {@code locked_until = max(현재 값, min(now + lease, claimedAt + leaseCap))} (2026-11-26 P5 D1).
     * <ul>
     *   <li>LOST: 토큰이 다르거나 PROCESSING이 아니다(다른 작업자가 가져갔거나 끝남).</li>
     *   <li>CAP_REACHED: 같은 토큰이지만 이미 만료됐고({@code now >= locked_until}), 그 만료 시각이 상한({@code claimedAt + leaseCap})이다.
     *       실제로 상한에 닿은 경우에만 나온다.</li>
     *   <li>EXPIRED: 같은 토큰이지만 상한 전에 일반 선점 시간이 지나 만료됐다.</li>
     *   <li>EXTENDED: 유효하다. 이미 상한까지 늘어나 있으면 바꾸지 않고(유효 시간을 줄이지 않음) 작업을 계속하게 한다.</li>
     * </ul>
     * 호출자는 EXTENDED가 아니면 처리를 멈춘다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ExtendResult extend(ClaimedEvent e, Duration lease, Duration leaseCap) {
        Row row = lockRow(e.id());
        Instant now = now();
        Ownership own = ownership(row, e.token(), now);
        Instant cap = e.claimedAt().plus(leaseCap);
        if (own == Ownership.LOST) {
            return ExtendResult.LOST;
        }
        if (own == Ownership.EXPIRED) {
            return row.lockedUntil() != null && !row.lockedUntil().isBefore(cap) ? ExtendResult.CAP_REACHED
                    : ExtendResult.EXPIRED;
        }
        if (!row.lockedUntil().isBefore(cap)) {
            return ExtendResult.EXTENDED;   // 상한까지 이미 늘어남: 아직 유효하므로 바꾸지 않고 계속
        }
        Instant next = min(now.plus(lease), cap);
        if (next.isBefore(row.lockedUntil())) {
            next = row.lockedUntil();   // 줄이지 않는다 (기존 값은 이미 상한 이하)
        }
        int n = jdbc.update("""
                UPDATE outbox_events SET locked_until = ?
                 WHERE id = ? AND claim_token = ? AND status = 'PROCESSING' AND locked_until > ?
                """, Timestamp.from(next), e.id(), e.token(), Timestamp.from(now));
        return n == 1 ? ExtendResult.EXTENDED : ExtendResult.LOST;
    }

    // ================================================================== ③ 저장 트랜잭션의 ⓪ 단계와 완료

    /** 저장 트랜잭션의 첫 문장: 행을 FOR UPDATE로 잡은 뒤 현재 시각으로 소유를 판단한다 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Ownership lockForSave(ClaimedEvent e) {
        Row row = lockRow(e.id());
        return ownership(row, e.token(), now());
    }

    /**
     * 현재 이벤트를 PUBLISHED로 바꾼다. 저장 트랜잭션의 마지막 문장이며, 이 시점의 현재 시각으로 다시 유효성을 확인한다
     * (저장 중 잠금 대기로 선점이 지났을 수 있다). 0이면 호출자가 결과 저장·다음 이벤트까지 전부 롤백한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int publish(ClaimedEvent e) {
        Timestamp now = Timestamp.from(now());
        return jdbc.update("""
                UPDATE outbox_events
                   SET status = 'PUBLISHED', published_at = ?, claim_token = NULL, locked_until = NULL
                 WHERE id = ? AND claim_token = ? AND status = 'PROCESSING' AND locked_until > ?
                """, now, e.id(), e.token(), now);
    }

    // ================================================================== ④ 실패·반납 (별도 짧은 트랜잭션)

    /**
     * 실패를 기록한다. 같은 토큰을 아직 가진 경우에만(만료됐어도 아무도 다시 선점하지 않았다면) 바꾼다.
     * 다른 작업자가 다시 선점했으면 false이고 아무것도 바꾸지 않는다(실패 횟수가 두 번 오르지 않음).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean recordFailure(ClaimedEvent e, OutboxFailurePolicy policy, OutboxFailurePolicy.Fail fail) {
        Row row = lockRow(e.id());
        if (!sameToken(row, e.token())) {
            return false;
        }
        Instant now = now();
        OutboxFailurePolicy.Next next = policy.next(fail, row.retryCount());
        int n = jdbc.update("""
                UPDATE outbox_events
                   SET status = ?, retry_count = ?, last_error = ?,
                       next_retry_at = CASE WHEN ? THEN next_retry_at ELSE ? END,
                       claim_token = NULL, locked_until = NULL,
                       dead_at = CASE WHEN ? THEN ?::timestamptz ELSE NULL END   -- 5-8 V5: DEAD 전환 시각 (다른 컬럼의 의미는 그대로)
                 WHERE id = ? AND claim_token = ? AND status = 'PROCESSING'
                """, next.dead() ? "DEAD" : "PENDING", next.retryCount(), next.lastError(), next.dead(),
                Timestamp.from(now.plus(next.delay())), next.dead(), Timestamp.from(now), e.id(), e.token());
        return n == 1;
    }

    /** 실패가 아닌 반납 (서킷 차단). retry_count는 그대로 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean release(ClaimedEvent e, OutboxFailurePolicy.Release release) {
        Row row = lockRow(e.id());
        if (!sameToken(row, e.token())) {
            return false;
        }
        Instant now = now();
        int n = jdbc.update("""
                UPDATE outbox_events
                   SET status = 'PENDING', next_retry_at = ?, last_error = ?, claim_token = NULL, locked_until = NULL
                 WHERE id = ? AND claim_token = ? AND status = 'PROCESSING'
                """, Timestamp.from(now.plus(release.delay())), release.lastError(), e.id(), e.token());
        return n == 1;
    }

    // ================================================================== helpers

    private Row lockRow(long id) {
        List<Row> rows = jdbc.query("""
                SELECT status, claim_token, locked_until, retry_count FROM outbox_events WHERE id = ? FOR UPDATE
                """, (rs, n) -> new Row(rs.getString(1), rs.getObject(2, UUID.class), instant(rs, "locked_until"),
                rs.getInt(4)), id);
        return rows.isEmpty() ? new Row("MISSING", null, null, 0) : rows.getFirst();
    }

    private static boolean sameToken(Row row, UUID token) {
        return "PROCESSING".equals(row.status()) && Objects.equals(row.token(), token);
    }

    private static Ownership ownership(Row row, UUID token, Instant now) {
        if (!sameToken(row, token)) {
            return Ownership.LOST;
        }
        return row.lockedUntil() != null && row.lockedUntil().isAfter(now) ? Ownership.VALID : Ownership.EXPIRED;
    }

    private ClaimedEvent event(ResultSet rs, UUID token, Instant claimedAt, Instant lockedUntil, boolean reclaimed)
            throws SQLException {
        return new ClaimedEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class), rs.getLong("user_id"),
                rs.getString("aggregate_type"), rs.getLong("aggregate_id"),
                OutboxEventType.valueOf(rs.getString("event_type")), jsonMapper.readTree(rs.getString("payload")),
                rs.getInt("retry_count"), reclaimed, token, claimedAt, lockedUntil, instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime v = rs.getObject(column, OffsetDateTime.class);
        return v == null ? null : v.toInstant();
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
