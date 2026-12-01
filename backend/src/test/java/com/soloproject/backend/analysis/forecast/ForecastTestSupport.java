package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.transaction.TransactionService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * FORECAST 통합 테스트 공통 (테스트 전용 DB, 가짜 거래만). Analytics는 WireMock(127.0.0.1 동적 포트)이고 응답은
 * {@link FakeForecaster}가 <b>받은 요청으로</b> {@link ForecastOracle}(정확한 정수 연산)로 계산한다. 실제 Python과의 일치는
 * {@code ForecastMeasurement}에서 따로 확인한다(이 가짜만으로 Python 정확성을 주장하지 않는다).
 */
@Import(MutableClock.Config.class)
abstract class ForecastTestSupport extends PostgresIntegrationTest {

    static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    static final FakeForecaster FORECASTER = new FakeForecaster();
    static WireMockServer server;

    @Autowired protected MutableClock clock;
    @Autowired protected OutboxRepository repository;
    @Autowired protected OutboxEventRecorder recorder;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired protected JsonMapper jsonMapper;
    @Autowired protected ForecastInputReader reader;
    @Autowired protected ForecastWriter writer;
    @Autowired protected PendingAnalysis pending;
    @Autowired protected ProfileService profileService;
    @Autowired protected TransactionService transactionService;

    protected TransactionTemplate tx;
    protected OutboxProperties props;
    protected HttpAnalyticsClient client;

    @BeforeAll
    static void startServer() {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1").extensions(FORECASTER));
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop();
    }

    @BeforeEach
    void resetAll() {
        clock.set(T0);
        server.resetAll();
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS)).willReturn(aResponse()
                .withTransformers(FakeForecaster.NAME)));
        FORECASTER.reset();
        tx = new TransactionTemplate(transactionManager);
        props = OutboxProperties.defaults();
        client = newClient(Duration.ofSeconds(2));
    }

    protected HttpAnalyticsClient newClient(Duration read) {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + server.port(),
                "fake-token-" + UUID.randomUUID(), Duration.ofSeconds(1), read,
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
    }

    protected ForecastStageHandler handler(AnalyticsClient c, ForecastConfig.Limits limits) {
        return new ForecastStageHandler(reader, writer, pending, c, limits, jsonMapper);
    }

    protected ForecastStageHandler handler() {
        return handler(client, new ForecastConfig.Limits(20000, 8_000_000));
    }

    protected OutboxRelay relay(StageHandler<?, ?>... handlers) {
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 1234), props,
                List.of(handlers), transactionManager);
    }

    protected OutboxRelay relay() {
        return relay(handler());
    }

    protected void drain(OutboxRelay relay) {
        for (int i = 0; i < 50 && relay.runOnce().processed() > 0; i++) {
            // 남은 이벤트
        }
    }

    // ------------------------------------------------------------------ data

    protected long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                email);
    }

    /** MONTHLY 프로필 (직접 INSERT: 프로필 트랜잭션의 알림 보강·이벤트 없이) */
    protected void profile(long userId, String asOf, long pay, long savings) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, ?, 'MONTHLY', ?, 25, ?)""", userId, LocalDate.parse(asOf), pay,
                savings);
    }

    protected void profile(long userId, String asOf) {
        profile(userId, asOf, 3_000_000, 0);
    }

    /** 완료된 import (수집 기간) */
    protected long coverage(long userId, String from, String to) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', ?, ?, 1345) RETURNING id""", Long.class,
                userId, UUID.randomUUID().toString().replace("-", "").repeat(2), LocalDate.parse(from), LocalDate.parse(to));
    }

    /** CSV 지출 행. FIXED면 billing_day = 그 날 (billingDay가 null이 아니면 그 값) */
    protected long row(long userId, String date, String desc, long amount, String expenseType, boolean anomaly) {
        LocalDate d = LocalDate.parse(date);
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, anomaly_reason,
                    anomaly_score, row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                userId, d, desc, desc.toLowerCase(), amount, expenseType,
                "UNCLASSIFIED".equals(expenseType) ? null : "DEFAULT",
                "FIXED".equals(expenseType) ? d.getDayOfMonth() : null, anomaly, anomaly ? "Z_SCORE" : null,
                anomaly ? new java.math.BigDecimal("3.100") : null,
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    protected long event(long userId, Map<String, ?> payload) {
        UUID id = tx.execute(s -> recorder.record(userId, "TRANSACTION", userId, OutboxEventType.ForecastRequested,
                payload));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

    protected long profileEvent(long userId) {
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, userId);
        return event(userId, Map.of("trigger", "PROFILE_UPDATED", "profile_version", v));
    }

    protected String status(long eventId) {
        return jdbcTemplate.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, eventId);
    }

    protected String lastError(long eventId) {
        return jdbcTemplate.queryForObject("SELECT last_error FROM outbox_events WHERE id = ?", String.class, eventId);
    }

    protected int retryCount(long eventId) {
        return jdbcTemplate.queryForObject("SELECT retry_count FROM outbox_events WHERE id = ?", Integer.class, eventId);
    }

    protected int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }

    protected Map<String, Object> snapshot(long userId, String targetMonth) {
        List<Map<String, Object>> l = jdbcTemplate.queryForList(
                "SELECT * FROM monthly_pattern_snapshots WHERE user_id = ? AND target_month = ?", userId,
                LocalDate.parse(targetMonth));
        return l.isEmpty() ? null : l.getFirst();
    }

    /** 마지막 요청 */
    protected JsonNode lastRequest() {
        return FORECASTER.requests.getLast();
    }

    /** 요청에서 오라클 기대값 */
    static ForecastOracle.Expected expectedFrom(JsonNode req) {
        List<ForecastOracle.Tx> txs = new ArrayList<>();
        for (JsonNode t : req.get("transactions")) {
            JsonNode bd = t.get("billing_day");
            txs.add(new ForecastOracle.Tx(t.get("transaction_id").longValue(),
                    LocalDate.parse(t.get("transacted_on").asString()), t.get("normalized_description").asString(),
                    t.get("description").asString(), t.get("amount_krw").longValue(), t.get("expense_type").asString(),
                    bd == null || bd.isNull() ? null : bd.intValue(), t.get("is_anomaly").booleanValue()));
        }
        return ForecastOracle.compute(LocalDate.parse(req.get("as_of_date").asString()),
                req.get("observed_days").intValue(), req.get("basis_calendar_days").intValue(), txs);
    }

    // ------------------------------------------------------------------ fake Analytics

    static final class FakeForecaster implements ResponseDefinitionTransformerV2 {
        static final String NAME = "fake-forecaster";
        private static final JsonMapper JSON = JsonMapper.builder().build();
        final List<JsonNode> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile java.util.function.IntConsumer beforeRespond = n -> { };
        volatile Set<Integer> failCalls = Set.of();
        volatile int statusOverride = 0;
        volatile String errorCode = null;
        volatile java.util.function.UnaryOperator<ObjectNode> mutate = r -> r;

        void reset() {
            requests.clear();
            calls.set(0);
            beforeRespond = n -> { };
            failCalls = Set.of();
            statusOverride = 0;
            errorCode = null;
            mutate = r -> r;
        }

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            int n = calls.incrementAndGet();
            JsonNode req = JSON.readTree(serveEvent.getRequest().getBodyAsString());
            requests.add(req);
            beforeRespond.accept(n);
            if (failCalls.contains(n)) {
                return ResponseDefinitionBuilder.responseDefinition().withStatus(500).build();
            }
            if (statusOverride != 0) {
                return ResponseDefinitionBuilder.responseDefinition().withStatus(statusOverride)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"" + errorCode + "\",\"message\":\"x\",\"timestamp\":\"2026-11-26T12:00:00+09:00\","
                                + "\"traceId\":\"t\",\"errors\":[]}").build();
            }
            ForecastOracle.Expected e = expectedFrom(req);
            ObjectNode res = JSON.createObjectNode();
            res.put("analytics_version", "rules-v4.1");
            for (String k : List.of("ledger_version", "analysis_version", "profile_version")) {
                res.put(k, req.get(k).longValue());
            }
            res.put("as_of_date", req.get("as_of_date").asString());
            res.put("target_month", e.targetMonth());
            res.put("predicted_monthly_expense", e.predicted());
            res.put("long_term_monthly_expense", e.longTerm());
            res.put("fixed_monthly_total", e.fixedTotal());
            res.put("variable_daily_average", e.dailyAverage());
            ArrayNode s = res.putArray("fixed_schedule");
            e.schedule().forEach(i -> s.addObject().put("name", i.name()).put("amount", i.amount())
                    .put("billing_day", i.billingDay()));
            res.put("anomaly_total", e.anomalyTotal());
            res.put("observed_days", e.observedDays());
            res.put("coverage_ratio", e.coverage());
            res.put("low_confidence", e.lowConfidence());
            return ResponseDefinitionBuilder.responseDefinition().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(JSON.writeValueAsString(mutate.apply(res))).build();
        }
    }
}
