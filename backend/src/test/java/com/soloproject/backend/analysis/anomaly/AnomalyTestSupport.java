package com.soloproject.backend.analysis.anomaly;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import com.soloproject.backend.analysis.classify.ClassificationConfig;
import com.soloproject.backend.analysis.classify.ClassificationInputReader;
import com.soloproject.backend.analysis.classify.ClassificationStageHandler;
import com.soloproject.backend.analysis.classify.ClassificationWriter;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.transaction.TransactionService;
import com.soloproject.backend.user.UserRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ANOMALY 통합 테스트 공통 (테스트 전용 DB, 가짜 거래만). Analytics는 WireMock(127.0.0.1 동적 포트)이다.
 * <ul>
 *   <li>{@link FakeDetector}: 받은 요청(targets ∪ baseline)으로 P4 규칙을 <b>정확한 정수 연산</b>으로 다시 계산해 응답한다
 *       (같은 카테고리, [minus12(t), t − 1], 10건 미만 INSUFFICIENT_SAMPLES, 표본분산 0 ZERO_VARIANCE, z ≥ 2.5 정확 판정,
 *       HALF_UP 출력). 그래서 요청에 기준 분포가 빠지면 결과가 달라져 테스트가 잡는다. 실제 Python과의 동등성은
 *       {@code AnomalyMeasurement}에서 따로 확인한다(이 가짜만으로 Python 동등성을 주장하지 않는다).</li>
 *   <li>{@link FakeClassifier}: 파이프라인 테스트용. 고정 카테고리 → FIXED(CATEGORY_RULE), 나머지 VARIABLE(DEFAULT).</li>
 * </ul>
 */
@Import(MutableClock.Config.class)
abstract class AnomalyTestSupport extends PostgresIntegrationTest {

    static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    static final FakeDetector DETECTOR = new FakeDetector();
    static final FakeClassifier CLASSIFIER = new FakeClassifier();
    static WireMockServer server;

    @Autowired protected MutableClock clock;
    @Autowired protected OutboxRepository repository;
    @Autowired protected OutboxEventRecorder recorder;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired protected JsonMapper jsonMapper;
    @Autowired protected AnomalyInputReader reader;
    @Autowired protected AnomalyWriter writer;
    @Autowired protected ClassificationInputReader classificationReader;
    @Autowired protected ClassificationWriter classificationWriter;
    @Autowired protected TransactionService transactionService;
    @Autowired protected UserRepository users;

    protected TransactionTemplate tx;
    protected OutboxProperties props;
    protected HttpAnalyticsClient client;

    @BeforeAll
    static void startServer() {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1").extensions(DETECTOR, CLASSIFIER));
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
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.ANOMALY_DETECTIONS)).willReturn(aResponse()
                .withTransformers(FakeDetector.NAME)));
        server.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS)).willReturn(aResponse()
                .withTransformers(FakeClassifier.NAME)));
        DETECTOR.reset();
        CLASSIFIER.calls.set(0);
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

    protected AnomalyStageHandler handler(int maxTargets, int maxBaseline, long maxWork) {
        return new AnomalyStageHandler(reader, writer, client, new AnomalyConfig.Limits(maxTargets, maxBaseline, maxWork),
                clock);
    }

    protected AnomalyStageHandler handler() {
        return handler(200, 5000, 200_000);
    }

    protected ClassificationStageHandler classifier() {
        return new ClassificationStageHandler(classificationReader, classificationWriter, client,
                new ClassificationConfig.Limits(500, 2000), clock);
    }

    protected OutboxRelay relay(StageHandler<?, ?>... handlers) {
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 1234), props,
                List.of(handlers), transactionManager);
    }

    protected OutboxRelay relay() {
        return relay(handler());
    }

    /** 처리할 것이 없을 때까지 */
    protected void drain(OutboxRelay relay) {
        for (int i = 0; i < 50 && relay.runOnce().processed() > 0; i++) {
            // 남은 이벤트 처리
        }
    }

    // ------------------------------------------------------------------ data

    protected long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                email);
    }

    protected void profile(long userId, String balanceAsOf) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday)
                VALUES (?, 1000000, ?, 'MONTHLY', 3000000, 25)""", userId, LocalDate.parse(balanceAsOf));
    }

    /** CSV 지출 행 */
    protected long row(long userId, String date, String category, long amount, String expenseType) {
        return row(userId, date, category, amount, expenseType, null);
    }

    protected long row(long userId, String date, String category, long amount, String expenseType, Long importId) {
        LocalDate d = LocalDate.parse(date);
        String desc = "m" + category.toLowerCase().replaceAll("[^a-z]", "") + amount;
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, import_id, source, transacted_on, description, normalized_description,
                    amount_krw, tx_type, category, expense_type, classification_reason, billing_day, row_fingerprint)
                VALUES (?, ?, 'CSV', ?, ?, ?, ?, 'EXPENSE', ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, importId, d, desc, desc, amount, category, expenseType,
                "UNCLASSIFIED".equals(expenseType) ? null : "DEFAULT",
                "FIXED".equals(expenseType) ? d.getDayOfMonth() : null,
                UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    /** 같은 카테고리에 날짜 [from, from + count − 1]의 변동비 count건 (금액은 1,000 + 37 × (i mod 9)) */
    protected List<Long> series(long userId, String from, int count, String category) {
        List<Long> ids = new ArrayList<>();
        LocalDate d = LocalDate.parse(from);
        for (int i = 0; i < count; i++) {
            ids.add(row(userId, d.plusDays(i).toString(), category, 1000 + 37L * (i % 9), "VARIABLE"));
        }
        return ids;
    }

    protected long importBatch(long userId) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-01-01', DATE '2019-12-31', 1345)
                RETURNING id""", Long.class, userId, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    protected long event(long userId, Map<String, ?> payload) {
        UUID id = tx.execute(s -> recorder.record(userId, "TRANSACTION", userId, OutboxEventType.AnomalyCheckRequested,
                payload));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

    protected static Map<String, Object> affected(String category, String date) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("category", category);
        m.put("date", date);
        return m;
    }

    protected Map<String, Object> tx(long id) {
        return jdbcTemplate.queryForMap("""
                SELECT expense_type, version, is_anomaly, anomaly_reason, anomaly_score, anomaly_checked_at, updated_at
                  FROM transactions WHERE id = ?""", id);
    }

    protected long ledger(long userId) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
    }

    protected long analysis(long userId) {
        return jdbcTemplate.queryForObject("SELECT analysis_version FROM users WHERE id = ?", Long.class, userId);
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

    /** 가장 최근 ForecastRequested 페이로드 */
    protected JsonNode forecastPayload() {
        return jsonMapper.readTree(jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE event_type = 'ForecastRequested' ORDER BY id DESC LIMIT 1
                """, String.class));
    }

    /** 같은 조건의 독립 SQL COUNT로 센 n(t). 12개월 전 날짜는 PostgreSQL interval 계산(말일 맞춤)을 쓴다 */
    protected int sqlBaselineCount(long userId, long targetId) {
        return count("""
                SELECT count(*)::int FROM transactions t JOIN transactions x ON x.id = ? AND x.user_id = ?
                 WHERE t.user_id = x.user_id AND t.category = x.category AND t.id <> x.id
                   AND t.transacted_on BETWEEN (x.transacted_on - interval '12 months')::date AND x.transacted_on - 1
                   AND t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE
                   AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE'""", targetId, userId);
    }

    /** 현재 원장을 처음부터 다시 계산한 기대 판정 (테스트 오라클, 사용자의 모든 적격 VARIABLE 거래) */
    protected Map<Long, Judgement> fullRecompute(long userId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT id, transacted_on, category, amount_krw FROM transactions t WHERE t.user_id = ?
                   AND t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE
                   AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE'""", userId);
        List<Item> pool = rows.stream().map(r -> new Item(((Number) r.get("id")).longValue(),
                ((java.sql.Date) r.get("transacted_on")).toLocalDate(), (String) r.get("category"),
                ((Number) r.get("amount_krw")).longValue())).toList();
        Map<Long, Judgement> out = new LinkedHashMap<>();
        for (Item t : pool) {
            out.put(t.id(), FakeDetector.judge(t, pool));
        }
        return out;
    }

    /** 저장된 판정 (is_anomaly, reason, score 문자열) */
    protected Judgement stored(long id) {
        Map<String, Object> m = tx(id);
        BigDecimal s = (BigDecimal) m.get("anomaly_score");
        return new Judgement((Boolean) m.get("is_anomaly"), (String) m.get("anomaly_reason"),
                s == null ? null : s.setScale(3).toPlainString(), -1, null, null);
    }

    record Item(long id, LocalDate date, String category, long amount) {
    }

    /** 판정 (sampleSize·mean·std는 비교에서 -1/null이면 무시) */
    record Judgement(boolean anomaly, String reason, String score, int sampleSize, String mean, String std) {

        Judgement stored() {
            return new Judgement(anomaly, reason, score, -1, null, null);
        }
    }

    // ------------------------------------------------------------------ fake Analytics

    static final class FakeDetector implements ResponseDefinitionTransformerV2 {
        static final String NAME = "fake-anomaly-detector";
        private static final JsonMapper JSON = JsonMapper.builder().build();
        private static final MathContext MC = new MathContext(50, RoundingMode.HALF_EVEN);

        final List<JsonNode> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile java.util.function.IntConsumer beforeRespond = n -> { };
        /** 이 호출 번호들은 500 (클라이언트 재시도 포함 번호) */
        volatile Set<Integer> failCalls = Set.of();
        volatile java.util.function.UnaryOperator<ObjectNode> mutate = r -> r;

        void reset() {
            requests.clear();
            calls.set(0);
            beforeRespond = n -> { };
            failCalls = Set.of();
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

        static Judgement judge(Item t, List<Item> pool) {
            LocalDate from = t.date().minusYears(1);   // 운영 코드와 독립: LocalDate는 2/29 − 1년 = 2/28 (같은 말일 맞춤)
            List<Long> samples = new ArrayList<>();
            for (Item p : pool) {
                if (p.category().equals(t.category()) && !p.date().isBefore(from) && p.date().isBefore(t.date())
                        && p.id() != t.id()) {
                    samples.add(p.amount());
                }
            }
            int n = samples.size();
            if (n < 10) {
                return new Judgement(false, "INSUFFICIENT_SAMPLES", null, n, null, null);
            }
            BigInteger bn = BigInteger.valueOf(n);
            BigInteger s = BigInteger.ZERO;
            BigInteger q = BigInteger.ZERO;
            for (long a : samples) {
                s = s.add(BigInteger.valueOf(a));
                q = q.add(BigInteger.valueOf(a).pow(2));
            }
            BigInteger varNum = bn.multiply(q).subtract(s.pow(2));                 // var = varNum / (n(n−1))
            BigInteger varDen = bn.multiply(bn.subtract(BigInteger.ONE));
            String mean = new BigDecimal(s).divide(new BigDecimal(bn), 2, RoundingMode.HALF_UP).toPlainString();
            if (varNum.signum() == 0) {
                return new Judgement(false, "ZERO_VARIANCE", null, n, mean, "0.00");
            }
            BigInteger devNum = bn.multiply(BigInteger.valueOf(t.amount())).subtract(s);   // dev = devNum / n
            // z ≥ 2.5 ⇔ dev ≥ 0 ∧ 4·devNum²·(n−1) ≥ 25·n·varNum
            boolean anomaly = devNum.signum() >= 0 && BigInteger.valueOf(4).multiply(devNum.pow(2))
                    .multiply(bn.subtract(BigInteger.ONE)).compareTo(BigInteger.valueOf(25).multiply(bn).multiply(varNum)) >= 0;
            BigDecimal var = new BigDecimal(varNum).divide(new BigDecimal(varDen), MC);
            BigDecimal std = var.sqrt(MC);
            BigDecimal z = new BigDecimal(devNum).divide(new BigDecimal(bn), MC).divide(std, MC);
            return new Judgement(anomaly, anomaly ? "Z_SCORE" : null, z.setScale(3, RoundingMode.HALF_UP).toPlainString(),
                    n, mean, std.setScale(2, RoundingMode.HALF_UP).toPlainString());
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
            Map<Long, Item> pool = new LinkedHashMap<>();
            for (String list : List.of("baseline", "targets")) {
                for (JsonNode e : req.get(list)) {
                    pool.put(e.get("transaction_id").longValue(), new Item(e.get("transaction_id").longValue(),
                            LocalDate.parse(e.get("transacted_on").asString()), e.get("category").asString(),
                            e.get("amount_krw").longValue()));
                }
            }
            List<Item> all = List.copyOf(pool.values());
            ObjectNode res = JSON.createObjectNode();
            res.put("analytics_version", "rules-v4.1");
            res.put("ledger_version", req.get("ledger_version").longValue());
            ArrayNode results = res.putArray("results");
            for (JsonNode t : req.get("targets")) {
                Judgement j = judge(pool.get(t.get("transaction_id").longValue()), all);
                ObjectNode r = results.addObject();
                r.put("transaction_id", t.get("transaction_id").longValue());
                r.put("version", t.get("version").longValue());
                r.put("is_anomaly", j.anomaly());
                putNullable(r, "anomaly_reason", j.reason());
                putNullable(r, "anomaly_score", j.score());
                r.put("sample_size", j.sampleSize());
                putNullable(r, "sample_mean", j.mean());
                putNullable(r, "sample_std", j.std());
            }
            return ResponseDefinitionBuilder.responseDefinition().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(JSON.writeValueAsString(mutate.apply(res))).build();
        }

        private static void putNullable(ObjectNode r, String name, String v) {
            if (v == null) {
                r.putNull(name);
            } else {
                r.put(name, v);
            }
        }
    }

    static final class FakeClassifier implements ResponseDefinitionTransformerV2 {
        static final String NAME = "fake-simple-classifier";
        static final Set<String> FIXED = Set.of("Mortgage & Rent", "Utilities", "Mobile Phone", "Internet",
                "Auto Insurance", "Television");
        private static final JsonMapper JSON = JsonMapper.builder().build();
        final AtomicInteger calls = new AtomicInteger();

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
            calls.incrementAndGet();
            JsonNode req = JSON.readTree(serveEvent.getRequest().getBodyAsString());
            ObjectNode res = JSON.createObjectNode();
            res.put("analytics_version", "rules-v4.1");
            res.put("ledger_version", req.get("ledger_version").longValue());
            ArrayNode results = res.putArray("results");
            for (JsonNode t : req.get("targets")) {
                ObjectNode r = results.addObject();
                r.put("transaction_id", t.get("transaction_id").longValue());
                r.put("version", t.get("version").longValue());
                boolean fixed = FIXED.contains(t.get("category").asString());
                r.put("expense_type", fixed ? "FIXED" : "VARIABLE");
                r.put("classification_reason", fixed ? "CATEGORY_RULE" : "DEFAULT");
                if (fixed) {
                    r.put("billing_day", LocalDate.parse(t.get("transacted_on").asString()).getDayOfMonth());
                } else {
                    r.putNull("billing_day");
                }
            }
            return ResponseDefinitionBuilder.responseDefinition().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(JSON.writeValueAsString(res)).build();
        }
    }
}
