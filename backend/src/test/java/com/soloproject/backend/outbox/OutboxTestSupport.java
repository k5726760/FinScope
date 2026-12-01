package com.soloproject.backend.outbox;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outbox relay 통합 테스트 공통 (테스트 전용 DB, 앱 Clock을 MutableClock으로 바꿈). 처리기는 테스트에만 있는 가짜다.
 * 가짜 처리기의 DB 변경 흔적은 MVP에서 쓰지 않는 {@code processed_events}에 남겨 실제 커밋·롤백을 확인한다.
 */
@Import(MutableClock.Config.class)
abstract class OutboxTestSupport extends PostgresIntegrationTest {

    static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    static final long FIXED_JITTER_MS = 1234;

    @Autowired
    protected MutableClock clock;

    @Autowired
    protected OutboxRepository repository;

    @Autowired
    protected OutboxEventRecorder recorder;

    @Autowired
    protected PlatformTransactionManager transactionManager;

    @Autowired
    protected JsonMapper jsonMapper;

    protected TransactionTemplate tx;
    protected OutboxProperties props;
    protected OutboxFailurePolicy policy;

    @BeforeEach
    void resetClock() {
        clock.set(T0);
        tx = new TransactionTemplate(transactionManager);
        props = OutboxProperties.defaults();
        policy = new OutboxFailurePolicy(props, () -> FIXED_JITTER_MS);
    }

    // ------------------------------------------------------------------ data

    protected long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                email);
    }

    protected long event(long userId, OutboxEventType type, Map<String, ?> payload) {
        UUID eventId = tx.execute(s -> recorder.record(userId, "TEST", userId, type, payload));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, eventId);
    }

    protected long event(long userId, OutboxEventType type) {
        return event(userId, type, Map.of("trigger", "TEST"));
    }

    protected Map<String, Object> row(long id) {
        return jdbcTemplate.queryForMap("""
                SELECT status, retry_count, claim_token, locked_until, next_retry_at, last_error, published_at,
                       created_at, payload::text AS payload, event_id, event_type, user_id
                  FROM outbox_events WHERE id = ?
                """, id);
    }

    protected String status(long id) {
        return (String) row(id).get("status");
    }

    protected int retryCount(long id) {
        return ((Number) row(id).get("retry_count")).intValue();
    }

    protected String lastError(long id) {
        return (String) row(id).get("last_error");
    }

    protected Instant ts(long id, String column) {
        Object v = row(id).get(column);
        return v == null ? null : ((java.sql.Timestamp) v).toInstant();
    }

    protected JsonNode payload(long id) {
        return jsonMapper.readTree((String) row(id).get("payload"));
    }

    protected int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }

    protected int markers() {
        return count("SELECT count(*)::int FROM processed_events");
    }

    protected static Instant micros(Instant i) {
        return i.truncatedTo(ChronoUnit.MICROS);
    }

    // ------------------------------------------------------------------ relay

    protected OutboxRelay relay(StageHandler<?, ?>... handlers) {
        return relay(props, handlers);
    }

    protected OutboxRelay relay(OutboxProperties p, StageHandler<?, ?>... handlers) {
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(p, () -> FIXED_JITTER_MS), p,
                List.of(handlers), transactionManager);
    }

    protected OutboxRepository.ClaimResult claim(OutboxEventType... types) {
        return tx.execute(s -> repository.claim(List.of(types), props.lease(), props.maxFailures()));
    }

    protected ClaimedEvent claimed(OutboxEventType... types) {
        OutboxRepository.ClaimResult r = claim(types);
        if (r instanceof OutboxRepository.Claimed c) {
            return c.event();
        }
        throw new AssertionError("expected a claim but got " + r);
    }

    /** 처리기 결과 흔적 (processed_events 한 행) */
    protected void marker(String consumer) {
        jdbcTemplate.update("INSERT INTO processed_events (consumer, event_id) VALUES (?, ?)", consumer,
                UUID.randomUUID());
    }

    static OutboxProperties withLease(OutboxProperties p, Duration lease, Duration cap) {
        return new OutboxProperties(p.enabled(), p.pollInterval(), p.maxPerTick(), lease, cap, p.workers(),
                p.maxFailures(), p.maxReschedules(), p.backoffBase(), p.backoffMax(), p.circuitOpenDelay(),
                p.circuitOpenJitter(), p.shutdownTimeout());
    }

    /** 가짜 처리기: 단계마다 동작을 바꿀 수 있다. 호출 횟수와 트랜잭션 상태를 기록한다 */
    static final class FakeHandler implements StageHandler<String, String> {
        final OutboxEventType type;
        Function<ClaimedEvent, String> prepare = e -> "input";
        CallFn call = (e, in, lease) -> "result";
        ApplyFn apply = (e, in, out) -> StageOutcome.completed();
        final AtomicInteger prepares = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger applies = new AtomicInteger();
        final List<Boolean> txActiveDuringCall = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Boolean> readOnlyDuringPrepare = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Long> appliedIds = new java.util.concurrent.CopyOnWriteArrayList<>();

        FakeHandler(OutboxEventType type) {
            this.type = type;
        }

        @Override
        public OutboxEventType type() {
            return type;
        }

        @Override
        public String prepare(ClaimedEvent event) {
            prepares.incrementAndGet();
            readOnlyDuringPrepare.add(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            return prepare.apply(event);
        }

        @Override
        public String call(ClaimedEvent event, String input, Lease lease) {
            calls.incrementAndGet();
            txActiveDuringCall.add(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive());
            return call.call(event, input, lease);
        }

        @Override
        public StageOutcome apply(ClaimedEvent event, String input, String result) {
            applies.incrementAndGet();
            appliedIds.add(event.id());
            return apply.apply(event, input, result);
        }
    }

    @FunctionalInterface
    interface CallFn {
        String call(ClaimedEvent e, String input, StageHandler.Lease lease);
    }

    @FunctionalInterface
    interface ApplyFn {
        StageOutcome apply(ClaimedEvent e, String input, String result);
    }

    static List<Long> ids(List<Map<String, Object>> rows) {
        List<Long> out = new ArrayList<>();
        rows.forEach(r -> out.add(((Number) r.get("id")).longValue()));
        return out;
    }
}
