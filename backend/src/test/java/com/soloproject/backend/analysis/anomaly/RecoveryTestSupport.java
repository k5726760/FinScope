package com.soloproject.backend.analysis.anomaly;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.analysis.classify.ClassificationConfig;
import com.soloproject.backend.analysis.classify.ClassificationStageHandler;
import com.soloproject.backend.analysis.forecast.ForecastConfig;
import com.soloproject.backend.analysis.forecast.ForecastFallbackReader;
import com.soloproject.backend.analysis.forecast.ForecastInputReader;
import com.soloproject.backend.analysis.forecast.ForecastStageHandler;
import com.soloproject.backend.analysis.forecast.ForecastWriter;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.recovery.AnalysisIntegrityReader;
import com.soloproject.backend.recovery.DeadEventRecoverySweep;
import com.soloproject.backend.recovery.RecoveryOutcomeRecorder;
import com.soloproject.backend.recovery.RecoveryPolicy;
import com.soloproject.backend.recovery.RecoveryRepository;

import tools.jackson.databind.JsonNode;

/**
 * DEAD 복구 통합 테스트 공통 (P5 5-8, 테스트 전용 DB). CLASSIFY·ANOMALY는 {@link AnomalyTestSupport}의 WireMock 가짜 분석기,
 * FORECAST는 결정적인 가짜 응답(요청 버전·기준일을 그대로 돌려줌)을 쓴다. 장애는 {@link Switch}가 실제 클라이언트 예외 종류
 * (Unavailable·Rejected·Usage)로 만들고, DEAD 전환은 relay의 실제 실패 정책(5회·백오프)을 거친다. 실제 relay는
 * <b>실제 복구 기록기</b>({@link RecoveryOutcomeRecorder})로 만든다.
 */
abstract class RecoveryTestSupport extends AnomalyTestSupport {

    @Autowired protected ForecastInputReader forecastReader;
    @Autowired protected ForecastWriter forecastWriter;
    @Autowired protected PendingAnalysis pendingAnalysis;
    @Autowired protected ForecastFallbackReader fallbackReader;
    @Autowired protected LedgerQueries ledgerQueries;
    @Autowired protected RecoveryRepository recoveries;
    @Autowired protected RecoveryOutcomeRecorder outcomeRecorder;
    @Autowired protected AnalysisIntegrityReader integrity;

    protected Switch sw;
    protected volatile RecoveryPolicy.Context ctx;

    @BeforeEach
    void recoverySetUp() {
        sw = new Switch(client);
        ctx = new RecoveryPolicy.Context(true, false);
    }

    /** 단계별 장애·호출 전 훅을 켜고 끄는 클라이언트 (실제 HTTP 클라이언트 위임) */
    protected static final class Switch implements AnalyticsClient {
        final AnalyticsClient http;
        volatile boolean failClassify;
        volatile boolean failAnomaly;
        volatile boolean failForecast;
        volatile Supplier<RuntimeException> failure = () -> new AnalyticsException.Unavailable(
                AnalyticsFailureKind.SERVER_ERROR, "/internal/v1/x", "r", 500, null);
        volatile Consumer<String> beforeCall = s -> { };
        final AtomicInteger forecastCalls = new AtomicInteger();

        Switch(AnalyticsClient http) {
            this.http = http;
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest r) {
            beforeCall.accept("classify");
            if (failClassify) {
                throw failure.get();
            }
            return http.classify(r);
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
            beforeCall.accept("anomaly");
            if (failAnomaly) {
                throw failure.get();
            }
            return http.detectAnomalies(r);
        }

        @Override
        public ForecastResponse forecast(ForecastRequest r) {
            beforeCall.accept("forecast");
            forecastCalls.incrementAndGet();
            if (failForecast) {
                throw failure.get();
            }
            long spent = 0;
            long anomaly = 0;
            for (ForecastRequest.Transaction t : r.transactions()) {
                if (t.isAnomaly()) {
                    anomaly += t.amountKrw();
                } else {
                    spent += t.amountKrw();
                }
            }
            BigDecimal coverage = BigDecimal.valueOf(r.observedDays()).divide(BigDecimal.valueOf(r.basisCalendarDays()),
                    2, MoneyRounding.DECIMAL_DISPLAY);
            return new ForecastResponse("test-v1", r.ledgerVersion(), r.analysisVersion(), r.profileVersion(),
                    r.asOfDate(), YearMonth.from(r.asOfDate()).toString(), BigInteger.valueOf(spent),
                    BigInteger.valueOf(spent), BigInteger.ZERO, new BigDecimal("0.00"), List.of(),
                    BigInteger.valueOf(anomaly), r.observedDays(), coverage, false);
        }
    }

    protected OutboxRelay fullRelay() {
        ClassificationStageHandler c = new ClassificationStageHandler(classificationReader, classificationWriter, sw,
                new ClassificationConfig.Limits(500, 2000), clock);
        AnomalyStageHandler a = new AnomalyStageHandler(reader, writer, sw, new AnomalyConfig.Limits(200, 5000, 200_000),
                clock);
        ForecastStageHandler f = new ForecastStageHandler(forecastReader, forecastWriter, pendingAnalysis, sw,
                new ForecastConfig.Limits(20000, 8_000_000), jsonMapper);
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props, List.of(c, a, f),
                transactionManager, outcomeRecorder);
    }

    protected DeadEventRecoverySweep sweep() {
        return new DeadEventRecoverySweep(jdbcTemplate, recoveries, users, recorder, props, integrity, pendingAnalysis,
                fallbackReader, ledgerQueries, jsonMapper, clock, transactionManager, () -> ctx);
    }

    protected DeadEventRecoverySweep.RunResult sweepOnce() {
        return sweep().runOnce(500, 100, 500);
    }

    // ------------------------------------------------------------------ 데이터·이벤트

    /** 프로필(2019-10-15)·수집 기간(2019 전체)·Food 변동비 15건(07-01부터) */
    protected long analysedUser(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        importBatch(u);
        series(u, "2019-07-01", 15, "Food");
        return u;
    }

    protected long record(long userId, OutboxEventType type, Map<String, ?> payload) {
        UUID id = tx.execute(s -> recorder.record(userId, "TRANSACTION", userId, type, payload));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

    /** 수동 등록과 같은 형식의 ClassificationRequested */
    protected long classifyEvent(long userId, long txId) {
        Map<String, Object> t = jdbcTemplate.queryForMap(
                "SELECT normalized_description, category, transacted_on FROM transactions WHERE id = ?", txId);
        String date = t.get("transacted_on").toString();
        return record(userId, OutboxEventType.ClassificationRequested, Map.of("trigger", "MANUAL_CREATED",
                "transaction_ids", List.of(txId), "affected", List.of(affected((String) t.get("category"), date)),
                "classification_affected", List.of(Map.of("normalized_description", t.get("normalized_description"),
                        "date", date))));
    }

    protected long forecastEvent(long userId) {
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, userId);
        return record(userId, OutboxEventType.ForecastRequested, Map.of("trigger", "PROFILE_UPDATED", "profile_version", v));
    }

    /** relay를 돌리며 시계를 15분씩 밀어 이 이벤트가 DEAD가 될 때까지 (실제 실패 정책 5회) */
    protected void runUntilDead(OutboxRelay relay, long eventId) {
        for (int i = 0; i < 12 && !"DEAD".equals(status(eventId)); i++) {
            relay.runOnce();
            if (!"DEAD".equals(status(eventId))) {
                clock.advance(java.time.Duration.ofMinutes(15));
            }
        }
        if (!"DEAD".equals(status(eventId))) {
            throw new AssertionError("event did not become DEAD: " + status(eventId));
        }
    }

    protected void drainAll(OutboxRelay relay) {
        for (int i = 0; i < 30; i++) {
            relay.runOnce();
            if (count("SELECT count(*) FROM outbox_events WHERE status IN ('PENDING', 'PROCESSING')") == 0) {
                return;
            }
            clock.advance(java.time.Duration.ofMinutes(15));
        }
    }

    protected UUID eventId(long id) {
        return jdbcTemplate.queryForObject("SELECT event_id FROM outbox_events WHERE id = ?", UUID.class, id);
    }

    protected long idOf(UUID eventId) {
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, eventId);
    }

    protected Instant deadAt(long id) {
        java.time.OffsetDateTime t = jdbcTemplate.queryForObject("SELECT dead_at FROM outbox_events WHERE id = ?",
                java.time.OffsetDateTime.class, id);
        return t == null ? null : t.toInstant();
    }

    protected JsonNode payload(long id) {
        return jsonMapper.readTree(jdbcTemplate.queryForObject("SELECT payload::text FROM outbox_events WHERE id = ?",
                String.class, id));
    }

    protected RecoveryRepository.Row row(UUID root) {
        return recoveries.find(root).orElseThrow();
    }

    /** 복구 계보(_relay.recovery.root_dead_event_id = root)를 가진 이벤트 id (생성 순) */
    protected List<Long> chain(UUID root) {
        return jdbcTemplate.queryForList("SELECT id FROM outbox_events WHERE payload -> '_relay' -> 'recovery' ->> "
                + "'root_dead_event_id' = ? ORDER BY id", Long.class, root.toString());
    }

    protected HttpAnalyticsClient http() {
        return client;
    }
}
