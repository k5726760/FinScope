package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.analysis.classify.ClassificationConfig;
import com.soloproject.backend.analysis.classify.ClassificationInputReader;
import com.soloproject.backend.analysis.classify.ClassificationStageHandler;
import com.soloproject.backend.analysis.classify.ClassificationWriter;
import com.soloproject.backend.analysis.forecast.ForecastConfig;
import com.soloproject.backend.analysis.forecast.ForecastFallbackReader;
import com.soloproject.backend.analysis.forecast.ForecastInputReader;
import com.soloproject.backend.analysis.forecast.ForecastOracle;
import com.soloproject.backend.analysis.forecast.ForecastOutcome;
import com.soloproject.backend.analysis.forecast.ForecastProvider;
import com.soloproject.backend.analysis.forecast.ForecastSource;
import com.soloproject.backend.analysis.forecast.ForecastStageHandler;
import com.soloproject.backend.analysis.forecast.ForecastView;
import com.soloproject.backend.analysis.forecast.ForecastWriter;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.importbatch.ImportWorker;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxProperties;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.OutboxRepository;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.recovery.AnalysisIntegrityReader;
import com.soloproject.backend.recovery.RecoveryOutcomeRecorder;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * P5 5-9 전체 분석 파이프라인 공통 시나리오 (테스트 전용 DB, 직접 만든 가상 거래·CSV만).
 * 실제 공개 API(가입·로그인·프로필·수동 거래·CSV 업로드·수정·삭제·분류 확정) → 실제 {@link ImportWorker} → 실제 CLASSIFY·ANOMALY·FORECAST
 * 처리기와 relay → {@link ForecastProvider}까지 한 흐름으로 돈다. Analytics만 하위 클래스가 정한다:
 * <ul>
 *   <li>{@code PipelineEndToEndIntegrationTest}: WireMock 가짜(기본 빌드). 가짜는 기대값과 같은 규칙으로 답하므로 이 테스트는 Core의
 *       연결·버전·이벤트·저장 정합성만 검증한다(분석 알고리즘의 독립 검증이 아니다).</li>
 *   <li>{@code PipelineEndToEndMeasurement}: 실제 loopback Python(선택 실행). 실제 분석 결과를 아래 독립 기대값과 비교한다.</li>
 * </ul>
 * <h2>기대값 (테스트가 직접 계산, 운영 코드를 쓰지 않음)</h2>
 * 분류 = 카테고리 규칙(고정 카테고리 → FIXED, 반복 제외 카테고리만 쓴 변동비 → VARIABLE) + 사용자 확정, 이상 판정 =
 * {@link AnomalyTestSupport.FakeDetector#judge}(P4 규칙 정확한 정수 연산), 예측 = {@link ForecastOracle}, 예산 알림 = SPEC §3.F 직접 계산.
 * 관측 일수는 CSV 기간(2019-01-01~10-15)이 기준 기간(07-01~09-30, 92일)을 모두 덮는다는 데이터 설계에서 나온 92일이다.
 */
@Import(MutableClock.Config.class)
abstract class PipelineScenarioSupport extends HttpApiTest {

    static final Instant T0 = Instant.parse("2026-11-26T03:00:00Z");
    static final LocalDate AS_OF = LocalDate.parse("2019-10-15");
    static final LocalDate BASIS_START = LocalDate.parse("2019-07-01");
    static final LocalDate BASIS_END = LocalDate.parse("2019-09-30");
    static final long RATE = 1345;
    static final long PAY = 3_000_000;
    static final String PASSWORD = "Passw0rd!demo";
    static final Set<String> FIXED_CATEGORIES = AnomalyTestSupport.FakeClassifier.FIXED;
    private static final DateTimeFormatter US = DateTimeFormatter.ofPattern("M/d/yyyy");

    @Autowired protected MutableClock clock;
    @Autowired protected OutboxRepository repository;
    @Autowired protected OutboxEventRecorder recorder;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired protected JsonMapper jsonMapper;
    @Autowired protected AnomalyInputReader anomalyReader;
    @Autowired protected AnomalyWriter anomalyWriter;
    @Autowired protected ClassificationInputReader classificationReader;
    @Autowired protected ClassificationWriter classificationWriter;
    @Autowired protected ForecastInputReader forecastReader;
    @Autowired protected ForecastWriter forecastWriter;
    @Autowired protected PendingAnalysis pendingAnalysis;
    @Autowired protected ForecastFallbackReader fallbackReader;
    @Autowired protected AnalysisIntegrityReader integrity;
    @Autowired protected RecoveryOutcomeRecorder outcomeRecorder;
    @Autowired protected ImportWorker worker;
    @Autowired protected ImportFileStorage storage;

    protected TransactionTemplate tx;
    protected final List<String> report = new ArrayList<>();

    /** 하위 클래스가 정하는 Analytics 클라이언트 (WireMock 또는 실제 Python) */
    protected abstract AnalyticsClient analytics();

    @BeforeEach
    void resetScenarioClock() {
        clock.set(T0);
        tx = new TransactionTemplate(transactionManager);
        report.clear();
    }

    protected void line(String fmt, Object... args) {
        String s = String.format(fmt, args);
        report.add(s);
        System.out.println(s);
    }

    // ================================================================== relay·provider (운영 처리기 그대로)

    protected OutboxRelay relay(AnalyticsClient c) {
        OutboxProperties props = OutboxProperties.defaults();
        List<StageHandler<?, ?>> handlers = List.of(
                new ClassificationStageHandler(classificationReader, classificationWriter, c,
                        new ClassificationConfig.Limits(500, 2000), clock),
                new AnomalyStageHandler(anomalyReader, anomalyWriter, c, new AnomalyConfig.Limits(200, 5000, 200_000), clock),
                new ForecastStageHandler(forecastReader, forecastWriter, pendingAnalysis, c,
                        new ForecastConfig.Limits(50_000, 25_000_000), jsonMapper));
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props, handlers,
                transactionManager, outcomeRecorder);
    }

    protected ForecastProvider provider(AnalyticsClient c) {
        return new ForecastProvider(forecastReader, fallbackReader, pendingAnalysis, c,
                new ForecastConfig.Limits(50_000, 25_000_000), jsonMapper, clock, transactionManager, integrity);
    }

    /** 처리할 것이 없을 때까지 (실패 백오프가 생기면 남은 PENDING으로 아래 검사가 잡는다) */
    protected int drain(OutboxRelay relay) {
        int total = 0;
        for (int i = 0; i < 200; i++) {
            int n = relay.runOnce().processed();
            total += n;
            if (n == 0) {
                break;
            }
        }
        return total;
    }

    // ================================================================== 가상 데이터

    /** A의 CSV: 2019-01-01~10-15, 고정비 2종(매달 같은 날), 매일 식료품, 3일마다 식당, 큰 식료품 2건(08-15 기준 기간, 10-12 알림 범위) */
    static byte[] csvA() {
        StringBuilder b = new StringBuilder("Date,Description,Amount,Transaction Type,Category,Account Name\n");
        LocalDate start = LocalDate.parse("2019-01-01");
        for (int i = 0; !start.plusDays(i).isAfter(AS_OF); i++) {
            LocalDate d = start.plusDays(i);
            if (d.getDayOfMonth() == 2) {
                b.append(csv(d, "Rent Payment", 1000, "Mortgage & Rent"));
            }
            if (d.getDayOfMonth() == 20) {
                b.append(csv(d, "City Power", 80, "Utilities"));
            }
            b.append(csv(d, "Fresh Market", 20 + i % 7, "Groceries"));
            if (i % 3 == 0) {
                b.append(csv(d, "Bistro X", 15 + i % 4, "Restaurants"));
            }
        }
        b.append(csv(LocalDate.parse("2019-10-12"), "Fresh Market", 400, "Groceries"));   // 이상 지출 후보 (알림 범위)
        b.append(csv(LocalDate.parse("2019-08-15"), "Fresh Market", 500, "Groceries"));   // 기준 기간 안 이상 지출 (예측에서 제외)
        return b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** B의 CSV: A와 같은 가맹점·날짜에 아주 다른 금액 (섞이면 A의 판정·예측이 크게 달라진다) */
    static byte[] csvB() {
        StringBuilder b = new StringBuilder("Date,Description,Amount,Transaction Type,Category,Account Name\n");
        LocalDate start = LocalDate.parse("2019-06-01");
        for (int i = 0; !start.plusDays(i).isAfter(AS_OF); i++) {
            LocalDate d = start.plusDays(i);
            b.append(csv(d, "Fresh Market", 900 + i % 5 * 300, "Groceries"));
            if (d.getDayOfMonth() == 2) {
                b.append(csv(d, "Rent Payment", 2500, "Mortgage & Rent"));
            }
        }
        return b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String csv(LocalDate d, String desc, long usd, String category) {
        return d.format(US) + "," + desc + "," + usd + ",debit," + category + ",Platinum Card\n";
    }

    // ================================================================== API 도우미

    private String auth(String token) {
        return bearer(token);
    }

    protected String putProfile(String token, String ifMatch, int expectStatus) {
        String body = json("currentBalance", 5_000_000, "balanceAsOf", AS_OF.toString(), "payCycle", "MONTHLY",
                "payAmount", PAY, "payday", 25, "payAnchorDate", null, "targetSavings", 0);
        Res r = ifMatch == null ? putJson("/api/v1/me/financial-profile", body, "Authorization", auth(token))
                : putJson("/api/v1/me/financial-profile", body, "Authorization", auth(token), "If-Match", ifMatch);
        assertThat(r.status()).as(r.body()).isEqualTo(expectStatus);
        return r.header("ETag");
    }

    protected Res postManual(String token, String key, String date, String desc, long amount, String category) {
        return postJson("/api/v1/me/transactions", json("transactedOn", date, "description", desc, "amount", amount,
                "txType", "EXPENSE", "category", category, "accountName", "Cash"),
                "Authorization", auth(token), "Idempotency-Key", key);
    }

    protected Res upload(String token, String key, byte[] file) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("sourceType", "KAGGLE_SAMPLE");
        fields.put("exchangeRate", "1345");
        return postMultipart("/api/v1/me/imports", "pipeline.csv", file, fields, "Authorization", auth(token),
                "Idempotency-Key", key);
    }

    protected String etag(String token, long txId) {
        Res r = get("/api/v1/me/transactions/" + txId, "Authorization", auth(token));
        assertThat(r.status()).isEqualTo(200);
        return r.header("ETag");
    }

    // ================================================================== DB 도우미

    protected long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    protected long[] versions(long u) {
        return jdbcTemplate.queryForObject("""
                SELECT u.ledger_version, u.analysis_version, COALESCE(p.version, -1)
                  FROM users u LEFT JOIN financial_profiles p ON p.user_id = u.id WHERE u.id = ?""",
                (rs, n) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, u);
    }

    protected int events(long u) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE user_id = ?", Integer.class, u);
    }

    protected int eventsOf(long u, String type) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE user_id = ? AND event_type = ?",
                Integer.class, u, type);
    }

    protected long txIdBy(long u, String date, String normalizedPrefix, long amount) {
        return jdbcTemplate.queryForObject("""
                SELECT id FROM transactions WHERE user_id = ? AND transacted_on = ? AND amount_krw = ?
                   AND normalized_description LIKE ? AND deleted_at IS NULL ORDER BY id LIMIT 1""", Long.class, u,
                LocalDate.parse(date), amount, normalizedPrefix + "%");
    }

    /** 사용자의 이벤트가 모두 끝났는가 (PENDING·PROCESSING·DEAD 0) */
    protected void assertSettled(long u) {
        List<Map<String, Object>> open = jdbcTemplate.queryForList("""
                SELECT id, event_type, status, last_error FROM outbox_events
                 WHERE user_id = ? AND status IN ('PENDING', 'PROCESSING', 'DEAD')""", u);
        assertThat(open).as("unfinished events of user %d", u).isEmpty();
    }

    /** 단계 계보: 각 CLASSIFIED 판정 이벤트의 부모는 같은 사용자의 분류 이벤트, 각 ANOMALY_CHECKED 예측 이벤트의 부모는 판정 이벤트 */
    protected void assertLineage(long u) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT e.event_type, e.payload ->> 'trigger' AS trig, p.event_type AS parent_type, p.user_id AS parent_user
                  FROM outbox_events e LEFT JOIN outbox_events p
                    ON p.event_id::text = e.payload -> '_relay' ->> 'parent_event_id'
                 WHERE e.user_id = ? AND e.payload -> '_relay' ->> 'parent_event_id' IS NOT NULL""", u);
        for (Map<String, Object> r : rows) {
            String type = (String) r.get("event_type");
            String parent = (String) r.get("parent_type");
            assertThat(((Number) r.get("parent_user")).longValue()).isEqualTo(u);
            if ("AnomalyCheckRequested".equals(type)) {
                assertThat(parent).isEqualTo("ClassificationRequested");
            } else if ("ForecastRequested".equals(type)) {
                assertThat(parent).isEqualTo("AnomalyCheckRequested");
            }
        }
        int nextStages = jdbcTemplate.queryForObject("""
                SELECT count(*)::int FROM outbox_events WHERE user_id = ?
                   AND ((event_type = 'AnomalyCheckRequested' AND payload ->> 'trigger' = 'CLASSIFIED')
                     OR (event_type = 'ForecastRequested' AND payload ->> 'trigger' = 'ANOMALY_CHECKED'))""",
                Integer.class, u);
        assertThat(rows).hasSize(nextStages);   // 다음 단계 이벤트는 모두 부모를 가진다
    }

    // ================================================================== 독립 기대값

    record Row(long id, LocalDate date, String category, long amount, String normalized, String description,
               String storedType, Integer billingDay, boolean overridden, boolean deleted) {
    }

    protected List<Row> rows(long u) {
        return jdbcTemplate.query("""
                SELECT id, transacted_on, category, amount_krw, normalized_description, description, expense_type,
                       billing_day, is_user_overridden, deleted_at IS NOT NULL
                  FROM transactions WHERE user_id = ? AND tx_type = 'EXPENSE' AND entry_kind = 'NORMAL'
                   AND is_excluded = FALSE ORDER BY id""", (rs, n) -> new Row(rs.getLong(1),
                rs.getObject(2, LocalDate.class), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6),
                rs.getString(7), (Integer) rs.getObject(8), rs.getBoolean(9), rs.getBoolean(10)), u);
    }

    /** 기대 분류: 사용자 확정값 그대로, 아니면 카테고리 규칙 */
    static String expectedType(Row r) {
        return r.overridden() ? r.storedType() : FIXED_CATEGORIES.contains(r.category()) ? "FIXED" : "VARIABLE";
    }

    /** 기대 이상 판정 (적격 VARIABLE 전체를 처음부터 다시 계산) */
    protected Map<Long, AnomalyTestSupport.Judgement> expectedJudgements(List<Row> rows) {
        List<AnomalyTestSupport.Item> pool = rows.stream().filter(r -> !r.deleted() && "VARIABLE".equals(expectedType(r)))
                .map(r -> new AnomalyTestSupport.Item(r.id(), r.date(), r.category(), r.amount())).toList();
        Map<Long, AnomalyTestSupport.Judgement> out = new LinkedHashMap<>();
        for (AnomalyTestSupport.Item t : pool) {
            out.put(t.id(), AnomalyTestSupport.FakeDetector.judge(t, pool));
        }
        return out;
    }

    protected AnomalyTestSupport.Judgement stored(long id) {
        Map<String, Object> m = jdbcTemplate.queryForMap(
                "SELECT is_anomaly, anomaly_reason, anomaly_score FROM transactions WHERE id = ?", id);
        BigDecimal s = (BigDecimal) m.get("anomaly_score");
        return new AnomalyTestSupport.Judgement((Boolean) m.get("is_anomaly"), (String) m.get("anomaly_reason"),
                s == null ? null : s.setScale(3).toPlainString(), -1, null, null);
    }

    protected ForecastOracle.Expected expectedForecast(List<Row> rows, Map<Long, AnomalyTestSupport.Judgement> j) {
        List<ForecastOracle.Tx> txs = new ArrayList<>();
        for (Row r : rows) {
            if (r.deleted() || r.date().isBefore(BASIS_START) || r.date().isAfter(BASIS_END)) {
                continue;
            }
            String type = expectedType(r);
            Integer day = "FIXED".equals(type) ? Integer.valueOf(r.date().getDayOfMonth()) : null;
            boolean anomaly = j.containsKey(r.id()) && j.get(r.id()).anomaly();
            txs.add(new ForecastOracle.Tx(r.id(), r.date(), r.normalized(), r.description(), r.amount(), type, day,
                    anomaly));
        }
        return ForecastOracle.compute(AS_OF, 92, 92, txs);   // CSV 기간이 기준 기간 92일을 모두 덮는다(데이터 설계)
    }

    /** SPEC §3.F: [기준일 − 6일, 기준일]에서 변동비(이상 지출 포함) 합계 > 일일 예산인 날짜 */
    static Set<LocalDate> expectedBudgetDays(List<Row> rows, long fixedTotal) {
        long budget = BigInteger.valueOf(Math.max(0, PAY - fixedTotal)).divide(BigInteger.valueOf(AS_OF.lengthOfMonth()))
                .longValueExact();
        Map<LocalDate, Long> sums = new LinkedHashMap<>();
        for (Row r : rows) {
            if (!r.deleted() && "VARIABLE".equals(expectedType(r)) && !r.date().isBefore(AS_OF.minusDays(6))
                    && !r.date().isAfter(AS_OF)) {
                sums.merge(r.date(), r.amount(), Long::sum);
            }
        }
        Set<LocalDate> out = new TreeSet<>();
        sums.forEach((d, s) -> {
            if (budget > 0 && s > budget) {
                out.add(d);
            }
        });
        return out;
    }

    static Set<Long> expectedAnomalyAlerts(List<Row> rows, Map<Long, AnomalyTestSupport.Judgement> j) {
        Set<Long> out = new TreeSet<>();
        for (Row r : rows) {
            if (!r.deleted() && j.containsKey(r.id()) && j.get(r.id()).anomaly() && !r.date().isBefore(AS_OF.minusDays(6))
                    && !r.date().isAfter(AS_OF)) {
                out.add(r.id());
            }
        }
        return out;
    }

    // ================================================================== 한 단계 끝의 전체 검증

    /** 누적 알림 기대값 (알림은 지워지지 않으므로 단계마다 합집합) */
    protected final Set<Long> anomalyAlertUnion = new TreeSet<>();
    protected final Set<LocalDate> budgetAlertUnion = new TreeSet<>();

    /**
     * 분류·판정·스냅샷·Provider·알림·계보를 독립 기대값과 비교한다.
     * @return 기대 예측 (비교 기록용)
     */
    protected ForecastOracle.Expected verifyUser(String phase, long u, AnalyticsClient c) {
        assertSettled(u);
        assertLineage(u);
        List<Row> rows = rows(u);
        int classified = 0;
        for (Row r : rows) {
            if (r.deleted()) {
                continue;
            }
            assertThat(r.storedType()).as("%s expense_type tx %d (%s)", phase, r.id(), r.category()).isEqualTo(expectedType(r));
            if ("FIXED".equals(r.storedType()) && !r.overridden()) {
                assertThat(r.billingDay()).as("billing_day tx %d", r.id()).isEqualTo(r.date().getDayOfMonth());
            }
            classified++;
        }
        Map<Long, AnomalyTestSupport.Judgement> j = expectedJudgements(rows);
        int anomalies = 0;
        for (Map.Entry<Long, AnomalyTestSupport.Judgement> e : j.entrySet()) {
            assertThat(stored(e.getKey())).as("%s judgement tx %d", phase, e.getKey()).isEqualTo(e.getValue().stored());
            anomalies += e.getValue().anomaly() ? 1 : 0;
        }
        for (Row r : rows) {
            if (!r.deleted() && !j.containsKey(r.id())) {
                assertThat(stored(r.id()).anomaly()).as("non-variable tx %d is not an anomaly", r.id()).isFalse();
            }
        }
        ForecastOracle.Expected f = expectedForecast(rows, j);
        long[] v = versions(u);
        Map<String, Object> s = jdbcTemplate.queryForMap("""
                SELECT * FROM monthly_pattern_snapshots WHERE user_id = ? AND target_month = DATE '2019-10-01'""", u);
        assertThat(((Date) s.get("as_of_date")).toLocalDate()).isEqualTo(AS_OF);
        assertThat(((Number) s.get("predicted_monthly_expense")).longValue()).as(phase + " predicted").isEqualTo(f.predicted());
        assertThat(((Number) s.get("long_term_monthly_expense")).longValue()).isEqualTo(f.longTerm());
        assertThat(((Number) s.get("fixed_monthly_total")).longValue()).isEqualTo(f.fixedTotal());
        assertThat(((BigDecimal) s.get("variable_daily_average")).toPlainString()).isEqualTo(f.dailyAverage());
        assertThat(((Number) s.get("anomaly_total")).longValue()).isEqualTo(f.anomalyTotal());
        assertThat(((Number) s.get("observed_days")).intValue()).isEqualTo(f.observedDays());
        assertThat(((BigDecimal) s.get("coverage_ratio")).toPlainString()).isEqualTo(f.coverage());
        assertThat(s.get("low_confidence")).isEqualTo(f.lowConfidence());
        JsonNode schedule = jsonMapper.readTree(s.get("fixed_schedule").toString());
        List<ForecastOracle.Item> stored = new ArrayList<>();
        schedule.forEach(i -> stored.add(new ForecastOracle.Item(i.get("name").asString(), i.get("amount").longValue(),
                i.get("billing_day").intValue())));
        assertThat(stored).as(phase + " fixed schedule").isEqualTo(f.schedule());
        assertThat(new long[] {((Number) s.get("ledger_version")).longValue(), ((Number) s.get("analysis_version")).longValue(),
                ((Number) s.get("profile_version")).longValue()}).as(phase + " snapshot versions = current").isEqualTo(v);

        ForecastOutcome o = provider(c).forecast(u);
        assertThat(o).isInstanceOf(ForecastOutcome.Available.class);
        ForecastView view = ((ForecastOutcome.Available) o).view();
        assertThat(view.source()).isEqualTo(ForecastSource.ANALYTICS);
        assertThat(view.predictedMonthlyExpense()).isEqualTo(f.predicted());
        assertThat(view.longTermMonthlyExpense()).isEqualTo(f.longTerm());
        assertThat(view.fixedMonthlyTotal()).isEqualTo(f.fixedTotal());
        assertThat(view.dailyAverage().toPlainString()).isEqualTo(f.dailyAverage());
        assertThat(view.fixedSchedule().stream().map(i -> new ForecastOracle.Item(i.name(), i.amount(), i.billingDay()))
                .toList()).isEqualTo(f.schedule());
        assertThat(view.versionsMatchCurrent()).isTrue();
        assertThat(view.analysisPending()).isFalse();
        assertThat(view.degraded()).isFalse();
        assertThat(view.analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.OK);
        assertThat(view.forecastRefreshFailed()).isFalse();

        anomalyAlertUnion.addAll(expectedAnomalyAlerts(rows, j));
        budgetAlertUnion.addAll(expectedBudgetDays(rows, f.fixedTotal()));
        assertThat(new TreeSet<>(jdbcTemplate.queryForList("""
                SELECT transaction_id FROM alerts WHERE user_id = ? AND alert_type = 'ANOMALY_DETECTED'""", Long.class, u)))
                .as(phase + " anomaly alerts").isEqualTo(anomalyAlertUnion);
        assertThat(new TreeSet<>(jdbcTemplate.queryForList("""
                SELECT alert_date FROM alerts WHERE user_id = ? AND alert_type = 'DAILY_BUDGET_EXCEEDED'""", LocalDate.class,
                u))).as(phase + " budget alerts").isEqualTo(budgetAlertUnion);
        line("%s user=%d rows=%d classified=%d anomalies=%d predicted=%d longTerm=%d fixed=%d daily=%s anomalyTotal=%d "
                        + "schedule=%d anomalyAlerts=%d budgetAlerts=%d versions=%d/%d/%d events=%d", phase, u, rows.size(),
                classified, anomalies, f.predicted(), f.longTerm(), f.fixedTotal(), f.dailyAverage(), f.anomalyTotal(),
                f.schedule().size(), anomalyAlertUnion.size(), budgetAlertUnion.size(), v[0], v[1], v[2], events(u));
        return f;
    }

    // ================================================================== 시나리오

    /**
     * 전체 흐름. 단계마다 실제 DB·버전·이벤트·스냅샷·Provider·알림을 기대값과 비교한다.
     *
     * @param afterEachDrain 단계가 끝날 때마다 하위 클래스가 덧붙이는 검사 (예: WireMock 요청의 사용자 혼입)
     */
    protected void runScenario(Consumer<String> afterEachDrain) {
        AnalyticsClient c = analytics();
        OutboxRelay relay = relay(c);
        String emailA = "pipe-a-" + UUID.randomUUID() + "@example.com";
        String emailB = "pipe-b-" + UUID.randomUUID() + "@example.com";
        String tokenA = signupVerifiedAndLogin(emailA, PASSWORD);
        String tokenB = signupVerifiedAndLogin(emailB, PASSWORD);
        long a = userId(emailA);
        long b = userId(emailB);

        // ---------------------------------------------------------- 1. 프로필·수동 거래·재전송
        String etagA = putProfile(tokenA, null, 201);
        String k1 = UUID.randomUUID().toString();
        Res m1 = postManual(tokenA, k1, "2019-10-14", "Bistro Cash", 23_000, "Restaurants");
        assertThat(m1.status()).isEqualTo(201);
        long m1Id = m1.json().get("transaction").get("id").longValue();
        Res m2 = postManual(tokenA, UUID.randomUUID().toString(), "2019-10-13", "Market Cash", 5_000, "Groceries");
        long m2Id = m2.json().get("transaction").get("id").longValue();
        long[] before = versions(a);
        int eventsBefore = events(a);
        Res again = postManual(tokenA, k1, "2019-10-14", "Bistro Cash", 23_000, "Restaurants");   // 같은 키 재전송
        assertThat(again.status()).isEqualTo(201);
        assertThat(again.json().get("transaction").get("id").longValue()).isEqualTo(m1Id);
        assertThat(versions(a)).isEqualTo(before);
        assertThat(events(a)).isEqualTo(eventsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ?", Integer.class, a))
                .isEqualTo(2);
        drain(relay);
        assertSettled(a);   // 관측 0일: FORECAST는 HTTP 없이 Skipped(PUBLISHED)
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM monthly_pattern_snapshots WHERE user_id = ?",
                Integer.class, a)).isZero();
        afterEachDrain.accept("phase1");
        line("phase1 manual+profile events=%d versions=%s", events(a), java.util.Arrays.toString(versions(a)));

        // ---------------------------------------------------------- 2. CSV 업로드 → 실제 워커 → 전체 파이프라인
        Res up = upload(tokenA, UUID.randomUUID().toString(), csvA());
        assertThat(up.status()).as(up.body()).isEqualTo(202);
        long importA = up.json().get("importId").longValue();
        putProfile(tokenB, null, 201);
        Res upB = upload(tokenB, UUID.randomUUID().toString(), csvB());
        assertThat(upB.status()).isEqualTo(202);
        assertThat(worker.drain()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches WHERE id = ?", String.class, importA))
                .isEqualTo("COMPLETED");
        drain(relay);
        afterEachDrain.accept("phase2");
        assertThat(eventsOf(a, "ClassificationRequested")).isEqualTo(3);   // 수동 2 + CSV 1
        ForecastOracle.Expected p2 = verifyUser("phase2", a, c);
        Set<Long> alertsBefore = new LinkedHashSet<>(anomalyAlertUnion);
        Set<LocalDate> budgetBefore = new LinkedHashSet<>(budgetAlertUnion);
        anomalyAlertUnion.clear();
        budgetAlertUnion.clear();
        verifyUser("phase2-userB", b, c);                                   // B도 자기 데이터만으로 기대값과 같다
        anomalyAlertUnion.clear();
        budgetAlertUnion.clear();
        anomalyAlertUnion.addAll(alertsBefore);
        budgetAlertUnion.addAll(budgetBefore);
        long spike = txIdBy(a, "2019-10-12", "fresh", 400 * RATE);
        assertThat(stored(spike).anomaly()).isTrue();

        // 소유권: B는 A의 거래·업로드를 볼 수도 바꿀 수도 없다 (404)
        assertThat(get("/api/v1/me/transactions/" + m1Id, "Authorization", auth(tokenB)).status()).isEqualTo(404);
        assertThat(patchJson("/api/v1/me/transactions/" + m1Id, json("amount", 1), "Authorization", auth(tokenB),
                "If-Match", "\"0\"").status()).isEqualTo(404);
        assertThat(get("/api/v1/me/imports/" + importA, "Authorization", auth(tokenB)).status()).isEqualTo(404);

        // 변화 없는 요청: 같은 파일 재업로드(새 키), 같은 값 프로필 PUT → 버전·이벤트 그대로
        before = versions(a);
        eventsBefore = events(a);
        Res dup = upload(tokenA, UUID.randomUUID().toString(), csvA());
        assertThat(dup.status()).isEqualTo(200);
        assertThat(dup.json().get("duplicateOf").longValue()).isEqualTo(importA);
        String etagSame = putProfile(tokenA, etagA, 200);
        assertThat(etagSame).isEqualTo(etagA);
        assertThat(worker.drain()).isZero();
        assertThat(drain(relay)).isZero();
        assertThat(versions(a)).isEqualTo(before);
        assertThat(events(a)).isEqualTo(eventsBefore);
        line("phase2 no-op requests: versions=%s events=%d", java.util.Arrays.toString(versions(a)), events(a));

        // ---------------------------------------------------------- 3. 수정·삭제·분류 확정·이웃 재분류 (한 번에 쌓고 처리)
        Res patched = patchJson("/api/v1/me/transactions/" + m1Id, json("amount", 230_000), "Authorization", auth(tokenA),
                "If-Match", etag(tokenA, m1Id));
        assertThat(patched.status()).isEqualTo(200);
        assertThat(delete("/api/v1/me/transactions/" + m2Id, "Authorization", auth(tokenA)).status()).isEqualTo(204);
        // 2019-10-01 = 1월 1일부터 273일째(273 % 3 == 0)라 CSV에 식당 거래가 있다: 15 + 273 % 4 = 16달러
        long bistro = txIdBy(a, "2019-10-01", "bistro", (15 + 273 % 4) * RATE);
        Res override = patchJson("/api/v1/me/transactions/" + bistro + "/expense-type", json("expenseType", "FIXED",
                "applyToSimilar", false), "Authorization", auth(tokenA), "If-Match", etag(tokenA, bistro));
        assertThat(override.status()).as(override.body()).isEqualTo(200);
        assertThat(postManual(tokenA, UUID.randomUUID().toString(), "2019-10-05", "Bistro X", 18_000, "Restaurants")
                .status()).isEqualTo(201);                                   // 같은 가맹점 이웃 재분류를 일으킨다
        assertThat(postManual(tokenA, UUID.randomUUID().toString(), "2019-09-10", "Corner Deli", 22_000, "Restaurants")
                .status()).isEqualTo(201);                                   // 기준 기간 안 평범한 금액: 예측이 바뀐다
        drain(relay);
        afterEachDrain.accept("phase3");
        ForecastOracle.Expected p3 = verifyUser("phase3", a, c);
        assertThat(stored(m1Id).anomaly()).as("edited amount re-judged").isTrue();
        assertThat(jdbcTemplate.queryForMap("SELECT expense_type, is_user_overridden FROM transactions WHERE id = ?", bistro))
                .containsEntry("expense_type", "FIXED").containsEntry("is_user_overridden", true);
        assertThat(jdbcTemplate.queryForObject("SELECT deleted_at IS NOT NULL FROM transactions WHERE id = ?", Boolean.class,
                m2Id)).isTrue();
        assertThat(p3.predicted()).as("a basis-period change moves the forecast").isNotEqualTo(p2.predicted());
        assertThat(p2.anomalyTotal()).as("basis-period anomaly is excluded from the forecast").isPositive();
        line("phase3 predicted %d -> %d", p2.predicted(), p3.predicted());

        // ---------------------------------------------------------- 4. 같은 결과의 재처리 (분석 결과 불변이면 analysis_version 그대로)
        before = versions(a);
        int forecastsBefore = eventsOf(a, "ForecastRequested");
        String overridePayload = jdbcTemplate.queryForObject("""
                SELECT payload::text FROM outbox_events WHERE user_id = ? AND event_type = 'AnomalyCheckRequested'
                   AND payload ->> 'trigger' = 'USER_OVERRIDE' ORDER BY id DESC LIMIT 1""", String.class, a);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = jsonMapper.readValue(overridePayload, Map.class);
        payload.remove("_relay");
        tx.executeWithoutResult(s -> recorder.record(a, "TRANSACTION", bistro, OutboxEventType.AnomalyCheckRequested,
                payload));
        drain(relay);
        afterEachDrain.accept("phase4");
        assertThat(versions(a)).as("same result keeps versions").isEqualTo(before);
        assertThat(eventsOf(a, "ForecastRequested")).isEqualTo(forecastsBefore + 1);   // 다음 단계는 기록된다
        ForecastOracle.Expected p4 = verifyUser("phase4", a, c);
        assertThat(p4).isEqualTo(p3);
        line("phase4 same-result reprocess: versions unchanged=%s forecastEvents=%d", true, eventsOf(a, "ForecastRequested"));
    }
}
