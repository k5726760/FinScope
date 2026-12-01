package com.soloproject.backend.analysis.classify;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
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
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.transaction.TransactionService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * CLASSIFY 통합 테스트 공통 (테스트 전용 DB, 가짜 거래만). Analytics는 WireMock(127.0.0.1 동적 포트)이고, 응답은
 * {@link FakeClassifier}가 <b>받은 요청으로 계산</b>한다: P4 규칙 중 카테고리 규칙과 "그 달·직전 2개월 각 1회" 반복 조건만 흉내 낸다.
 * 그래서 요청에 이력이 빠지면 결과가 달라져 테스트가 잡는다. 실제 Python과의 동등성은 측정 테스트에서 따로 확인한다.
 */
@Import(MutableClock.Config.class)
abstract class ClassifyTestSupport extends PostgresIntegrationTest {

    static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    static final FakeClassifier CLASSIFIER = new FakeClassifier();
    static WireMockServer server;

    @Autowired protected MutableClock clock;
    @Autowired protected OutboxRepository repository;
    @Autowired protected OutboxEventRecorder recorder;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired protected JsonMapper jsonMapper;
    @Autowired protected ClassificationInputReader reader;
    @Autowired protected ClassificationWriter writer;
    @Autowired protected TransactionService transactionService;

    protected TransactionTemplate tx;
    protected OutboxProperties props;
    protected HttpAnalyticsClient client;

    @BeforeAll
    static void startServer() {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1").extensions(CLASSIFIER));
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
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS)).willReturn(aResponse()
                .withTransformers(FakeClassifier.NAME)));
        CLASSIFIER.reset();
        tx = new TransactionTemplate(transactionManager);
        props = OutboxProperties.defaults();
        client = newClient();
    }

    protected HttpAnalyticsClient newClient() {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + server.port(),
                "fake-token-" + UUID.randomUUID(), Duration.ofSeconds(1), Duration.ofSeconds(2),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofMillis(10))), jsonMapper);
    }

    protected ClassificationStageHandler handler(int maxTargets, int maxPool) {
        return new ClassificationStageHandler(reader, writer, client,
                new ClassificationConfig.Limits(maxTargets, maxPool), clock);
    }

    protected OutboxRelay relay(ClassificationStageHandler handler) {
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 1234), props,
                List.of(handler), transactionManager);
    }

    protected OutboxRelay relay() {
        return relay(handler(500, 2000));
    }

    // ------------------------------------------------------------------ data

    protected long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                email);
    }

    /** CSV 지출 행 (분류 적격). expenseType이 FIXED면 billing_day는 거래일 */
    protected long row(long userId, String date, String desc, String category, long amount, String expenseType) {
        return row(userId, date, desc, category, amount, expenseType, false, null);
    }

    protected long row(long userId, String date, String desc, String category, long amount, String expenseType,
                       boolean overridden, Long importId) {
        LocalDate d = LocalDate.parse(date);
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, expense_type, classification_reason, billing_day, is_user_overridden,
                    row_fingerprint)
                VALUES (?, ?, 'CSV', ?, ?, ?, ?, 'EXPENSE', ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, importId, d, desc, desc, amount, category, expenseType,
                overridden ? "USER_OVERRIDE" : "UNCLASSIFIED".equals(expenseType) ? null : "DEFAULT",
                "FIXED".equals(expenseType) ? d.getDayOfMonth() : null, overridden,
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    protected long importBatch(long userId) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-01-01', DATE '2019-12-31', 1345)
                RETURNING id""", Long.class, userId, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    protected long event(long userId, Map<String, ?> payload) {
        UUID id = tx.execute(s -> recorder.record(userId, "TRANSACTION", userId, OutboxEventType.ClassificationRequested,
                payload));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

    protected Map<String, Object> tx(long id) {
        return jdbcTemplate.queryForMap("""
                SELECT expense_type, classification_reason, billing_day, version, is_anomaly, anomaly_reason,
                       anomaly_score, is_user_overridden FROM transactions WHERE id = ?""", id);
    }

    protected long ledger(long userId) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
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

    /** 가장 최근 AnomalyCheckRequested 페이로드 */
    protected JsonNode anomalyPayload() {
        return jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE event_type = 'AnomalyCheckRequested' ORDER BY id DESC LIMIT 1
                """, String.class));
    }

    protected int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }

    protected static List<Long> ids(JsonNode array, String field) {
        List<Long> out = new ArrayList<>();
        array.forEach(n -> out.add(n.get(field).longValue()));
        return out;
    }

    // ------------------------------------------------------------------ fake Analytics

    /**
     * 받은 분류 요청으로 응답을 계산하는 WireMock 변환기. 카테고리 규칙(FIXED 카테고리 → FIXED, billing_day = 그 날) 다음에
     * "같은 가맹점이 그 달·직전 2개월에 각각 정확히 1회 + 금액 ±5%"면 RECURRING_PATTERN, 아니면 VARIABLE/DEFAULT.
     * (제외 카테고리·결제일 ±3일 규칙은 흉내 내지 않는다 — 실제 규칙은 Python이 기준이다.)
     */
    static final class FakeClassifier implements ResponseDefinitionTransformerV2 {
        static final String NAME = "fake-classifier";
        static final Set<String> FIXED = Set.of("Mortgage & Rent", "Utilities", "Mobile Phone", "Internet",
                "Auto Insurance", "Television");
        private static final JsonMapper JSON = JsonMapper.builder().build();

        final List<JsonNode> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile java.util.function.IntConsumer beforeRespond = n -> { };
        volatile int failWith500OnCall = -1;
        volatile java.util.function.UnaryOperator<ObjectNode> mutate = r -> r;

        void reset() {
            requests.clear();
            calls.set(0);
            beforeRespond = n -> { };
            failWith500OnCall = -1;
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
            if (n == failWith500OnCall) {
                return ResponseDefinitionBuilder.responseDefinition().withStatus(500).build();
            }
            List<JsonNode> pool = new ArrayList<>();
            req.get("history").forEach(pool::add);
            req.get("targets").forEach(pool::add);
            ObjectNode res = JSON.createObjectNode();
            res.put("analytics_version", "rules-v4.1");
            res.put("ledger_version", req.get("ledger_version").longValue());
            ArrayNode results = res.putArray("results");
            for (JsonNode t : req.get("targets")) {
                if (t.get("is_user_overridden").booleanValue()) {
                    continue;
                }
                LocalDate d = LocalDate.parse(t.get("transacted_on").asString());
                ObjectNode r = results.addObject();
                r.put("transaction_id", t.get("transaction_id").longValue());
                r.put("version", t.get("version").longValue());
                if (FIXED.contains(t.get("category").asString())) {
                    r.put("expense_type", "FIXED");
                    r.put("classification_reason", "CATEGORY_RULE");
                    r.put("billing_day", d.getDayOfMonth());
                } else if (recurring(t, d, pool)) {
                    r.put("expense_type", "FIXED");
                    r.put("classification_reason", "RECURRING_PATTERN");
                    r.put("billing_day", d.getDayOfMonth());
                } else {
                    r.put("expense_type", "VARIABLE");
                    r.put("classification_reason", "DEFAULT");
                    r.putNull("billing_day");
                }
            }
            return ResponseDefinitionBuilder.responseDefinition().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(JSON.writeValueAsString(mutate.apply(res))).build();
        }

        private static boolean recurring(JsonNode t, LocalDate d, List<JsonNode> pool) {
            String desc = t.get("normalized_description").asString();
            long amount = t.get("amount_krw").longValue();
            for (int k = 0; k < 3; k++) {
                YearMonth m = YearMonth.from(d).minusMonths(k);
                List<JsonNode> inMonth = pool.stream().filter(p -> p.get("normalized_description").asString().equals(desc)
                        && YearMonth.from(LocalDate.parse(p.get("transacted_on").asString())).equals(m)).toList();
                if (inMonth.size() != 1 || Math.abs(inMonth.getFirst().get("amount_krw").longValue() - amount) * 20 > amount) {
                    return false;
                }
            }
            return true;
        }
    }
}
