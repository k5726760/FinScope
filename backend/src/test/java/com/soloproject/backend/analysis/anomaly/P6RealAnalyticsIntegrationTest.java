package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soloproject.backend.analysis.forecast.ForecastOracle;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import tools.jackson.databind.JsonNode;

/**
 * P6-7c 실제 FastAPI 연동 (선택 실행: 클래스 단위 {@code P6_REAL_ANALYTICS=true}, 없으면 컨텍스트도 만들지 않고 건너뛴다).
 * 이 테스트가 띄운 loopback uvicorn({@link RealAnalyticsSupport.Uvicorn})에 컨텍스트의 운영 Analytics 클라이언트(운영 timeout·재시도·서킷)
 * 주소만 맞춘다. relay(운영 처리기)·공개 API·{@code ForecastProvider}가 모두 같은 클라이언트와 서킷을 쓴다. 데이터는 테스트 DB의 합성
 * 데이터뿐이며 실제 사용자 데이터·D1이 아니다.
 * <ul>
 *   <li>기대값은 테스트가 독립 계산한다: 분류·판정·예측·알림은 P5 {@link PipelineScenarioSupport}의 독립 기대값(카테고리 규칙,
 *       {@code FakeDetector.judge}, {@link ForecastOracle}, SPEC §3.F), 런웨이·급여는 SPEC §3.D·§3.E를 그대로 옮긴 일자별 계산
 *       ({@link #simulate}). 운영 계산기·Python 함수를 기대값으로 쓰지 않는다.</li>
 *   <li>송신 트랜잭션: {@link RealAnalyticsSupport.Recording}이 실제 송신 스레드(동기 호출 스레드)에서 Spring 트랜잭션 상태를 직접 읽고,
 *       같은 계정의 다른 세션에 열린 트랜잭션 수를 센다.</li>
 * </ul>
 * 결과 기록: {@code build/reports/p67c-real-analytics.txt}.
 */
@EnabledIfEnvironmentVariable(named = "P6_REAL_ANALYTICS", matches = "true")
@Import(RealAnalyticsSupport.Config.class)
class P6RealAnalyticsIntegrationTest extends PipelineScenarioSupport {

    private static final Path REPORT = Path.of("build", "reports", "p67c-real-analytics.txt");
    private static final RealAnalyticsSupport.Uvicorn UVICORN =
            new RealAnalyticsSupport.Uvicorn(Path.of("build", "reports", "p67c-uvicorn.log"));
    private static final List<String> OUT = new CopyOnWriteArrayList<>();
    private static final RealAnalyticsSupport.Recorder REC = RealAnalyticsSupport.RECORDER;
    private static final long SAFE = 9_007_199_254_740_991L;
    private static final long MAX = 999_999_999_999L;

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry r) {
        r.add("app.analytics.base-url", UVICORN::baseUrl);
        r.add("app.analytics.internal-token", () -> UVICORN.token);
    }

    @BeforeAll
    static void startUvicorn() {
        long pid = UVICORN.start();
        rep("uvicorn started pid=%d port=%d (127.0.0.1)", pid, UVICORN.port);
    }

    @AfterAll
    static void stopUvicorn() throws Exception {
        rep("uvicorn stop: %s", UVICORN.stop());
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, String.join(System.lineSeparator(), OUT) + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    static void rep(String fmt, Object... args) {
        String s = String.format(fmt, args);
        OUT.add(s);
        System.out.println("[P6-7c] " + s);
    }

    @Autowired private AnalyticsClient client;

    @Override
    protected AnalyticsClient analytics() {
        return client;   // 컨텍스트의 운영 클라이언트(기록기로 감쌈) = 공개 API와 같은 서킷
    }

    private CircuitBreaker cb() {
        return REC.real.circuitBreaker();
    }

    @BeforeEach
    void resetRecorder() {
        REC.reset();
        cb().reset();   // 테스트 사이 서킷 상태 공유 방지 (기존 테스트들과 같은 초기화)
    }

    // ================================================================== 도우미

    private String login(String email) {
        Res r = postJson("/api/v1/auth/login", json("email", email, "password", PASSWORD));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }

    private Res api(String method, String path, String body, String token) {
        return switch (method) {
            case "GET" -> get(path, "Authorization", bearer(token));
            case "POST" -> postJson(path, body, "Authorization", bearer(token));
            case "PATCH" -> patchJson(path, body == null ? "{}" : body, "Authorization", bearer(token));
            default -> throw new IllegalArgumentException(method);
        };
    }

    /** 조회가 바꿀 수 있는 테이블 전체 (조회 부작용 검사) */
    private String dump() {
        StringBuilder b = new StringBuilder();
        for (String t : List.of("users", "financial_profiles", "transactions", "monthly_pattern_snapshots", "alerts",
                "outbox_events", "outbox_recoveries", "import_batches", "idempotency_keys")) {
            b.append(t).append(jdbcTemplate.queryForList("SELECT row(x.*)::text FROM " + t + " x ORDER BY 1", String.class))
                    .append('\n');
        }
        return b.toString();
    }

    private void assertCallsOutsideTransaction(List<RealAnalyticsSupport.Call> calls, String what) {
        assertThat(calls).as(what + " real Analytics calls").isNotEmpty();
        for (RealAnalyticsSupport.Call c : calls) {
            assertThat(c.txActive()).as("%s %s on %s: Spring transaction active", what, c.method(), c.thread()).isFalse();
            assertThat(c.txReadOnly()).as("%s %s read-only flag", what, c.method()).isFalse();
            if (c.otherOpenTx() >= 0) {
                assertThat(c.otherOpenTx()).as("%s %s other sessions with open transactions", what, c.method()).isZero();
            }
        }
    }

    private List<RealAnalyticsSupport.Call> callsSince(int from) {
        return List.copyOf(REC.calls.subList(from, REC.calls.size()));
    }

    // ------------------------------------------------------------------ 독립 런웨이 계산 (SPEC §3.D 그대로)

    record Sim(String status, long netCashflow, LocalDate shortage, LocalDate recovery, LocalDate depletion, boolean beyond,
               long minBalance, List<Long> monthEnds, Long runwayDays, LocalDate startDate) {
    }

    /**
     * 시작 잔액·기준일·MONTHLY 급여·변동 일평균·고정비 일정으로 60개 달력 월을 하루씩 계산한다. 하루 순서: 변동비 → 고정비(결제일이 말일보다
     * 크면 말일) → 급여 전 판정(0 이하 = 부족, 최저 잔액) → 급여 → 하루 끝 회복. 내부 잔액은 반올림하지 않고, 표시값만 0 방향 버림.
     */
    static Sim simulate(long balance, LocalDate asOf, long pay, int payday, BigDecimal daily, List<ForecastOracle.Item> schedule,
                        long monthlyIncome, long longTerm) {
        BigDecimal bal = BigDecimal.valueOf(balance);
        BigDecimal min = bal;
        LocalDate firstNonPositive = null;
        LocalDate recovery = null;
        List<Long> ends = new ArrayList<>();
        YearMonth first = YearMonth.from(asOf);
        LocalDate start = asOf.plusDays(1);
        for (int m = 0; m < 60; m++) {
            YearMonth ym = first.plusMonths(m);
            for (LocalDate d = ym.atDay(1); !d.isAfter(ym.atEndOfMonth()); d = d.plusDays(1)) {
                if (d.isBefore(start)) {
                    continue;
                }
                bal = bal.subtract(daily);
                for (ForecastOracle.Item i : schedule) {
                    if (Math.min(i.billingDay(), ym.lengthOfMonth()) == d.getDayOfMonth()) {
                        bal = bal.subtract(BigDecimal.valueOf(i.amount()));
                    }
                }
                if (bal.signum() <= 0 && firstNonPositive == null) {
                    firstNonPositive = d;
                }
                if (bal.compareTo(min) < 0) {
                    min = bal;
                }
                if (d.getDayOfMonth() == payday) {
                    bal = bal.add(BigDecimal.valueOf(pay));
                }
                if (firstNonPositive != null && recovery == null && bal.signum() > 0) {
                    recovery = d;
                }
            }
            ends.add(bal.setScale(0, RoundingMode.DOWN).longValueExact());
        }
        long net = monthlyIncome - longTerm;
        long minDisplay = min.setScale(0, RoundingMode.DOWN).longValueExact();
        if (net >= 0) {
            return firstNonPositive == null
                    ? new Sim("SUSTAINABLE", net, null, null, null, false, minDisplay, ends, null, start)
                    : new Sim("CASH_SHORTAGE", net, firstNonPositive, recovery, null, false, minDisplay, ends, null, start);
        }
        return firstNonPositive == null
                ? new Sim("DEPLETING", net, null, null, null, true, minDisplay, ends, null, start)
                : new Sim("DEPLETING", net, null, null, firstNonPositive, false, minDisplay, ends,
                        ChronoUnit.DAYS.between(asOf, firstNonPositive), start);
    }

    private static LocalDate date(JsonNode n) {
        return n == null || n.isNull() ? null : LocalDate.parse(n.asString());
    }

    private void assertRunway(JsonNode body, Sim s, String what) {
        assertThat(body.get("status").asString()).as(what + " status").isEqualTo(s.status());
        assertThat(body.get("netCashflow").longValue()).as(what + " netCashflow").isEqualTo(s.netCashflow());
        assertThat(date(body.get("startDate"))).isEqualTo(s.startDate());
        assertThat(date(body.get("shortageDate"))).as(what + " shortageDate").isEqualTo(s.shortage());
        assertThat(date(body.get("recoveryDate"))).as(what + " recoveryDate").isEqualTo(s.recovery());
        assertThat(date(body.get("depletionDate"))).as(what + " depletionDate").isEqualTo(s.depletion());
        assertThat(body.get("depletesBeyondHorizon").booleanValue()).isEqualTo(s.beyond());
        assertThat(body.get("minBalance").longValue()).as(what + " minBalance").isEqualTo(s.minBalance());
        List<Long> ends = new ArrayList<>();
        body.get("monthlyBalances").forEach(mb -> ends.add(mb.get("endBalance").longValue()));
        assertThat(ends).as(what + " monthly end balances (60)").hasSize(60).isEqualTo(s.monthEnds());
        JsonNode rd = body.get("runwayDays");
        assertThat(rd == null || rd.isNull() ? null : rd.longValue()).isEqualTo(s.runwayDays());
    }

    // ================================================================== ① 실제 파이프라인 + P6 공개 API

    @Test
    void realPipelineThenP6PublicApisMatchIndependentExpectations() {
        long t0 = System.nanoTime();
        runScenario(phase -> { });   // 실제 CSV·수동 거래·수정·삭제·분류 확정 → 실제 CLASSIFY·ANOMALY·FORECAST (독립 기대값과 비교)
        List<RealAnalyticsSupport.Call> pipeline = List.copyOf(REC.calls);
        assertCallsOutsideTransaction(pipeline, "pipeline");
        rep("① pipeline: %d real HTTP calls (CLASSIFY %d, ANOMALY %d, FORECAST %d), threads=%s, txActive=0, otherOpenTx=0, "
                        + "%d ms, scenario lines: %s", pipeline.size(),
                pipeline.stream().filter(c -> c.method().equals("CLASSIFY")).count(),
                pipeline.stream().filter(c -> c.method().equals("ANOMALY")).count(),
                pipeline.stream().filter(c -> c.method().equals("FORECAST")).count(),
                pipeline.stream().map(RealAnalyticsSupport.Call::thread).distinct().toList(),
                (System.nanoTime() - t0) / 1_000_000, report);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE status <> 'PUBLISHED'",
                Integer.class)).as("every event processed by the real pipeline").isZero();

        String emailA = jdbcTemplate.queryForObject("SELECT email FROM users WHERE email LIKE 'pipe-a-%'", String.class);
        String emailB = jdbcTemplate.queryForObject("SELECT email FROM users WHERE email LIKE 'pipe-b-%'", String.class);
        long a = userId(emailA);
        String tokenA = login(emailA);
        String tokenB = login(emailB);
        List<Row> rows = rows(a);
        ForecastOracle.Expected f = expectedForecast(rows, expectedJudgements(rows));
        BigDecimal daily = new BigDecimal(f.dailyAverage());

        // ---- 예측
        String before = dump();
        int c0 = REC.calls.size();
        Res fr = api("GET", "/api/v1/me/forecast", null, tokenA);
        assertThat(fr.status()).as(fr.body()).isEqualTo(200);
        JsonNode fb = fr.json();
        assertThat(fb.get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(fb.get("fallbackReason").isNull()).isTrue();
        assertThat(fb.get("degraded").booleanValue()).isFalse();
        assertThat(fb.get("analysisIntegrity").asString()).isEqualTo("OK");
        assertThat(fb.get("forecastRefreshFailed").booleanValue()).isFalse();
        assertThat(fb.get("predictedMonthlyExpense").longValue()).isEqualTo(f.predicted());
        assertThat(fb.get("longTermMonthlyExpense").longValue()).isEqualTo(f.longTerm());
        assertThat(fb.get("fixedMonthlyTotal").longValue()).isEqualTo(f.fixedTotal());
        assertThat(new BigDecimal(fb.get("variableDailyAverage").asString())).isEqualByComparingTo(daily);
        assertThat(fb.get("anomalyTotal").longValue()).isEqualTo(f.anomalyTotal());
        assertThat(fb.get("observedDays").intValue()).isEqualTo(f.observedDays());
        assertThat(new BigDecimal(fb.get("coverageRatio").asString())).isEqualByComparingTo(new BigDecimal(f.coverage()));
        assertThat(fb.get("lowConfidence").booleanValue()).isEqualTo(f.lowConfidence());
        List<ForecastOracle.Item> sched = new ArrayList<>();
        fb.get("fixedSchedule").forEach(i -> sched.add(new ForecastOracle.Item(i.get("name").asString(), i.get("amount").longValue(),
                i.get("billingDay").intValue())));
        assertThat(sched).isEqualTo(f.schedule());
        List<RealAnalyticsSupport.Call> fc = callsSince(c0);
        assertThat(fc).hasSize(1).allSatisfy(c -> assertThat(c.thread()).startsWith("http-nio"));
        assertCallsOutsideTransaction(fc, "GET forecast");

        // ---- 런웨이 (저장된 프로필: 잔액 5,000,000·기준일 2019-10-15·MONTHLY 3,000,000·25일)
        Sim base = simulate(5_000_000, AS_OF, PAY, 25, daily, f.schedule(), PAY, f.longTerm());
        c0 = REC.calls.size();
        Res rr = api("GET", "/api/v1/me/runway", null, tokenA);
        assertThat(rr.status()).as(rr.body()).isEqualTo(200);
        assertThat(rr.json().get("monthlyIncome").longValue()).isEqualTo(PAY);
        assertThat(rr.json().get("longTermMonthlyExpense").longValue()).isEqualTo(f.longTerm());
        assertThat(rr.json().get("forecast").get("source").asString()).isEqualTo("ANALYTICS");
        assertRunway(rr.json(), base, "runway");
        assertCallsOutsideTransaction(callsSince(c0), "GET runway");

        // ---- 런웨이 시뮬레이션 (잔액만 300,000)
        Sim low = simulate(300_000, AS_OF, PAY, 25, daily, f.schedule(), PAY, f.longTerm());
        c0 = REC.calls.size();
        Res sr = api("POST", "/api/v1/me/runway/simulations", "{\"currentBalance\":300000}", tokenA);
        assertThat(sr.status()).as(sr.body()).isEqualTo(200);
        assertRunway(sr.json(), low, "runway simulation 300,000");
        assertCallsOutsideTransaction(callsSince(c0), "POST runway/simulations");

        // ---- 급여 시뮬레이션 (월 3,500,000, 목표 저축 100,000) — SPEC §3.E 직접 계산
        long newIncome = 3_500_000;
        long savings = 100_000;
        long net = PAY - f.longTerm();
        long incomeDelta = newIncome - PAY;
        long deficit = net < 0 ? -net : 0;
        long extraMonthly = Math.max(0, incomeDelta - deficit - savings);
        long extraDaily = extraMonthly / YearMonth.from(AS_OF).lengthOfMonth();   // 2019-10: 31일, 0 방향 버림
        long remaining = Math.max(0, deficit - incomeDelta);
        Sim raised = simulate(5_000_000, AS_OF, newIncome, 25, daily, f.schedule(), newIncome, f.longTerm());
        c0 = REC.calls.size();
        // 2026-12-03 P6-7d 개선 WU-C: 급여 시뮬레이션 → 소득 시뮬레이션 (MONTHLY 인상이라 E = N, 이전 기대값과 같은 의미)
        Res gr = api("POST", "/api/v1/me/income-simulations", "{\"requestedMonthlyIncome\":3500000,\"targetSavings\":100000}",
                tokenA);
        assertThat(gr.status()).as(gr.body()).isEqualTo(200);
        JsonNode g = gr.json();
        assertThat(g.get("currentMonthlyIncome").longValue()).isEqualTo(PAY);
        assertThat(g.get("effectiveMonthlyIncome").longValue()).isEqualTo(newIncome);
        assertThat(g.get("simulatedPayAmount").longValue()).isEqualTo(newIncome);
        assertThat(g.get("incomeChange").longValue()).isEqualTo(incomeDelta);
        assertThat(g.get("existingDeficit").longValue()).isEqualTo(deficit);
        assertThat(g.get("extraMonthlyBudget").longValue()).isEqualTo(extraMonthly);
        assertThat(g.get("extraDailyBudget").longValue()).isEqualTo(extraDaily);
        assertThat(g.get("newMonthlyDeficit").longValue()).isEqualTo(remaining);
        assertThat(g.get("newRunway").get("status").asString()).isEqualTo(raised.status());
        assertThat(date(g.get("newRunway").get("depletionDate"))).isEqualTo(raised.depletion());
        assertCallsOutsideTransaction(callsSince(c0), "POST income-simulations");
        assertThat(dump()).as("read-only P6 APIs changed nothing").isEqualTo(before);
        rep("① P6 APIs (user A): forecast predicted=%d longTerm=%d fixed=%d daily=%s anomalyTotal=%d; runway %s net=%d min=%d "
                        + "shortage=%s recovery=%s depletion=%s; sim(300,000) %s shortage=%s recovery=%s min=%d; salary(3.5M, "
                        + "savings 100k) delta=%d deficit=%d extraMonthly=%d extraDaily=%d remaining=%d newStatus=%s",
                f.predicted(), f.longTerm(), f.fixedTotal(), f.dailyAverage(), f.anomalyTotal(), base.status(), base.netCashflow(),
                base.minBalance(), base.shortage(), base.recovery(), base.depletion(), low.status(), low.shortage(),
                low.recovery(), low.minBalance(), incomeDelta, deficit, extraMonthly, extraDaily, remaining, raised.status());

        // ---- 알림: 실제 파이프라인이 만든 알림 조회·읽음 (Python 호출 없음)
        c0 = REC.calls.size();
        Res al = api("GET", "/api/v1/me/alerts?limit=100", null, tokenA);
        assertThat(al.status()).isEqualTo(200);
        Set<Long> anomalyTx = new TreeSet<>();
        Set<LocalDate> budgetDays = new TreeSet<>();
        List<Long> ids = new ArrayList<>();
        al.json().get("items").forEach(i -> {
            ids.add(i.get("id").longValue());
            if (i.get("alertType").asString().equals("ANOMALY_DETECTED")) {
                anomalyTx.add(i.get("transactionId").longValue());
            } else {
                budgetDays.add(LocalDate.parse(i.get("alertDate").asString()));
            }
            assertThat(i.get("isRead").booleanValue()).isFalse();
        });
        assertThat(anomalyTx).as("anomaly alerts = independent expectation").isEqualTo(anomalyAlertUnion);
        assertThat(budgetDays).as("budget alerts = independent expectation").isEqualTo(budgetAlertUnion);
        assertThat(ids).isNotEmpty();
        long first = ids.getFirst();
        assertThat(api("PATCH", "/api/v1/me/alerts/" + first + "/read", null, tokenA).status()).isEqualTo(204);
        assertThat(api("PATCH", "/api/v1/me/alerts/" + first + "/read", null, tokenA).status()).isEqualTo(204);   // 반복도 204
        assertThat(api("PATCH", "/api/v1/me/alerts/" + first + "/read", null, tokenB).status()).isEqualTo(404);  // 다른 사용자
        Res unread = api("GET", "/api/v1/me/alerts?unreadOnly=true&limit=100", null, tokenA);
        List<Long> unreadIds = new ArrayList<>();
        unread.json().get("items").forEach(i -> unreadIds.add(i.get("id").longValue()));
        assertThat(unreadIds).doesNotContain(first).hasSize(ids.size() - 1);
        Res bAlerts = api("GET", "/api/v1/me/alerts?limit=100", null, tokenB);
        List<Long> bIds = new ArrayList<>();
        bAlerts.json().get("items").forEach(i -> bIds.add(i.get("id").longValue()));
        assertThat(bIds).doesNotContainAnyElementsOf(ids);
        assertThat(callsSince(c0)).as("alert APIs call no Analytics").isEmpty();
        rep("① alerts user A: %d (anomaly %d, budget %d), read 204·repeat 204·other user 404, unread after=%d; user B alerts=%d",
                ids.size(), anomalyTx.size(), budgetDays.size(), unreadIds.size(), bIds.size());
    }

    // ================================================================== ② 금액 정밀도·안전 정수 (실제 Python)

    private long seedUser(String email) {
        signupVerifiedAndLogin(email, PASSWORD);
        long u = userId(email);
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 5000000, ?, 'MONTHLY', ?, 25, 0)""", u, AS_OF, PAY);
        return u;
    }

    private void coverage(long u, String from, String to) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', ?, ?, 1345)""", u,
                UUID.randomUUID().toString().replace("-", "").repeat(2), LocalDate.parse(from), LocalDate.parse(to));
    }

    private ForecastOracle.Tx insert(long u, LocalDate d, String desc, long amount, String type) {
        Integer billing = "FIXED".equals(type) ? d.getDayOfMonth() : null;
        long id = jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', ?, 'DEFAULT', ?, FALSE, ?) RETURNING id""", Long.class,
                u, d, desc, desc.toLowerCase(), amount, type, billing, UUID.randomUUID().toString().replace("-", "").repeat(2));
        return new ForecastOracle.Tx(id, d, desc.toLowerCase(), desc, amount, type, billing, false);
    }

    @Test
    void maximumInputAmountsKeepExactPrecisionAndThe9008RowCaseIsOutOfRangeWithRealPython() {
        // ---- (a) 최대 입력 금액 999,999,999,999원 거래가 들어간 정상 범위 예측: 정수·소수 정밀도 그대로
        long u = seedUser("max@example.com");
        String token = login("max@example.com");
        coverage(u, "2019-07-01", "2019-09-30");
        List<ForecastOracle.Tx> txs = new ArrayList<>();
        for (String d : List.of("2019-07-05", "2019-08-05", "2019-09-05")) {
            txs.add(insert(u, LocalDate.parse(d), "Big Rent", MAX, "FIXED"));
        }
        for (LocalDate d = LocalDate.parse("2019-07-01"); !d.isAfter(LocalDate.parse("2019-09-30")); d = d.plusDays(1)) {
            txs.add(insert(u, d, "Daily Shop", 12_345 + d.getDayOfMonth(), "VARIABLE"));
        }
        txs.add(insert(u, LocalDate.parse("2019-08-20"), "Huge Purchase", MAX, "VARIABLE"));
        ForecastOracle.Expected f = ForecastOracle.compute(AS_OF, 92, 92, txs);
        REC.measureBytes = true;
        String before = dump();
        int c0 = REC.calls.size();
        Res fr = api("GET", "/api/v1/me/forecast", null, token);
        assertThat(fr.status()).as(fr.body()).isEqualTo(200);
        JsonNode b = fr.json();
        assertThat(b.get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(b.get("predictedMonthlyExpense").longValue()).isEqualTo(f.predicted());
        assertThat(b.get("longTermMonthlyExpense").longValue()).isEqualTo(f.longTerm());
        assertThat(b.get("fixedMonthlyTotal").longValue()).isEqualTo(f.fixedTotal()).isEqualTo(MAX);
        assertThat(b.get("variableDailyAverage").asString()).isEqualTo(f.dailyAverage());
        assertThat(f.predicted()).isGreaterThan(Integer.MAX_VALUE).isLessThan(SAFE);
        Sim s = simulate(5_000_000, AS_OF, PAY, 25, new BigDecimal(f.dailyAverage()), f.schedule(), PAY, f.longTerm());
        Res rr = api("GET", "/api/v1/me/runway", null, token);
        assertThat(rr.status()).as(rr.body()).isEqualTo(200);
        assertRunway(rr.json(), s, "max-amount runway");
        assertThat(dump()).isEqualTo(before);
        List<RealAnalyticsSupport.Call> calls = callsSince(c0);
        assertCallsOutsideTransaction(calls, "max-amount");
        rep("② (a) max amount: %d rows, FIXED 999,999,999,999 ×3 + VARIABLE 999,999,999,999 ×1; predicted=%d longTerm=%d "
                        + "daily=%s (exact, Java oracle = real Python = API); runway %s min=%d depletion=%s; request bytes=%s",
                txs.size(), f.predicted(), f.longTerm(), f.dailyAverage(), s.status(), s.minBalance(), s.depletion(),
                calls.stream().map(c -> String.valueOf(c.requestBytes())).toList());

        // ---- (b) AGENTS §9.3: 999,999,999,999원 × 9,008건, 수집 30일
        long v = seedUser("trillion@example.com");
        String tv = login("trillion@example.com");
        coverage(v, "2019-09-01", "2019-09-30");
        List<Object[]> batch = new ArrayList<>();
        for (int i = 0; i < 9_008; i++) {
            batch.add(new Object[] {v, LocalDate.of(2019, 9, 1 + i % 30), "Big" + i, "big" + i, MAX,
                UUID.randomUUID().toString().replace("-", "").repeat(2)});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, classification_reason, is_anomaly, row_fingerprint)
                VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', 'VARIABLE', 'DEFAULT', FALSE, ?)""", batch);
        BigDecimal sum = jdbcTemplate.queryForObject("SELECT sum(amount_krw)::numeric FROM transactions WHERE user_id = ?",
                BigDecimal.class, v);
        assertThat(sum).isEqualByComparingTo("9007999999990992");
        assertThat(sum.compareTo(BigDecimal.valueOf(SAFE))).as("sum exceeds 2^53 - 1").isPositive();
        // 기대: 일평균 = 합 ÷ 30, 31일 예측 = ⌈합 × 31 ÷ 30⌉ (SPEC §3.B·oracle과 같은 식)
        BigDecimal predicted = sum.multiply(BigDecimal.valueOf(31)).divide(BigDecimal.valueOf(30), 0, RoundingMode.CEILING);
        String before2 = dump();
        c0 = REC.calls.size();
        Res big = api("GET", "/api/v1/me/forecast", null, tv);
        List<RealAnalyticsSupport.Call> bc = callsSince(c0);
        rep("② (b) 9,008 rows: PostgreSQL sum=%s (> 2^53-1), expected 31-day predicted=%s; GET forecast -> %d %s; real calls=%s",
                sum.toPlainString(), predicted.toPlainString(), big.status(), big.body().length() > 300
                        ? big.body().substring(0, 300) : big.body(),
                bc.stream().map(c -> c.method() + ":" + c.outcome() + ":" + c.millis() + "ms:" + c.requestBytes() + "B").toList());
        assertThat(bc).as("the forecast request reached the real Python").hasSize(1);
        assertCallsOutsideTransaction(bc, "9008 forecast");
        assertThat(big.status()).isEqualTo(422);
        assertThat(big.json().get("code").asString()).isEqualTo("AMOUNT_OUT_OF_RANGE");
        for (String[] call : new String[][] {{"GET", "/api/v1/me/runway", null},
            {"POST", "/api/v1/me/runway/simulations", "{\"currentBalance\":0}"},
            {"POST", "/api/v1/me/income-simulations", "{\"requestedMonthlyIncome\":3500000}"}}) {
            Res r = api(call[0], call[1], call[2], tv);
            assertThat(r.status()).as(call[1] + " " + r.body()).isEqualTo(422);
            assertThat(r.json().get("code").asString()).isEqualTo("AMOUNT_OUT_OF_RANGE");
        }
        assertThat(dump()).as("422 leaves the DB unchanged").isEqualTo(before2);
        rep("② (b) runway / runway simulation / salary simulation -> 422 AMOUNT_OUT_OF_RANGE, DB unchanged; total real calls=%d",
                callsSince(c0).size());
    }

    // ================================================================== ③ 실제 서버 장애·폴백·서킷 자연 복구

    @Test
    void realServerOutageFallsBackOpensTheCircuitNaturallyAndRecovers() throws Exception {
        long u = seedUser("fb@example.com");
        String token = login("fb@example.com");
        coverage(u, "2019-07-01", "2019-09-30");
        List<ForecastOracle.Tx> txs = new ArrayList<>();
        for (LocalDate d = LocalDate.parse("2019-07-01"); !d.isAfter(LocalDate.parse("2019-09-30")); d = d.plusDays(1)) {
            txs.add(insert(u, d, "Market", 20_000 + d.getDayOfMonth() * 10L, "VARIABLE"));
        }
        txs.add(insert(u, LocalDate.parse("2019-09-02"), "Rent", 600_000, "FIXED"));
        // 실제 FORECAST 단계로 스냅샷을 만든다 (SNAPSHOT 폴백 재료)
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, u);
        tx.executeWithoutResult(st -> recorder.record(u, "TRANSACTION", u, OutboxEventType.ForecastRequested,
                Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
        OutboxRelay relay = relay(client);
        assertThat(drain(relay)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?",
                Integer.class, u)).isOne();
        long p = seedUser("pending@example.com");
        String tp = login("pending@example.com");
        coverage(p, "2019-07-01", "2019-09-30");
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    next_retry_at) VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested',
                    '{"trigger":"MANUAL_CREATED","transaction_ids":[1]}', 'PENDING', now() + interval '1 hour')""", p);
        Res ok = api("GET", "/api/v1/me/forecast", null, token);
        assertThat(ok.json().get("source").asString()).isEqualTo("ANALYTICS");
        String before = dump();

        // ---- 실제 서버 정지 → 연결 실패 → 재시도 1회 → SNAPSHOT 폴백, 서킷이 자연히 OPEN 될 때까지 반복
        rep("③ stop uvicorn: %s", UVICORN.stop());
        List<String> trace = new ArrayList<>();
        int requests = 0;
        while (cb().getState() == CircuitBreaker.State.CLOSED && requests < 15) {
            long s = System.nanoTime();
            Res r = api("GET", "/api/v1/me/forecast", null, token);
            requests++;
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            assertThat(r.json().get("source").asString()).isEqualTo("SNAPSHOT");
            assertThat(r.json().get("fallbackReason").asString()).isEqualTo("ANALYTICS_OUTAGE");
            assertThat(r.json().get("degraded").booleanValue()).isTrue();
            trace.add(String.format("%d:%dms:failed=%d:%s", requests, (System.nanoTime() - s) / 1_000_000,
                    cb().getMetrics().getNumberOfFailedCalls(), cb().getState()));
        }
        assertThat(cb().getState()).as("circuit opened naturally by real connection failures").isEqualTo(CircuitBreaker.State.OPEN);
        rep("③ outage: %d requests until OPEN (each = 2 real attempts, connection refused), trace=%s", requests, trace);
        int c0 = REC.calls.size();
        long s = System.nanoTime();
        Res open = api("GET", "/api/v1/me/forecast", null, token);
        long openMs = (System.nanoTime() - s) / 1_000_000;
        assertThat(open.json().get("source").asString()).isEqualTo("SNAPSHOT");
        assertThat(open.json().get("fallbackReason").asString()).isEqualTo("ANALYTICS_OUTAGE");
        assertThat(callsSince(c0)).hasSize(1).allSatisfy(c -> assertThat(c.outcome()).isEqualTo("CircuitOpen"));
        Res pend = api("GET", "/api/v1/me/forecast", null, tp);
        assertThat(pend.status()).isEqualTo(503);
        assertThat(pend.json().get("code").asString()).isEqualTo("ANALYSIS_IN_PROGRESS");   // 분석 대기가 폴백보다 먼저
        assertThat(dump()).as("fallback reads wrote nothing").isEqualTo(before);
        rep("③ while OPEN: forecast SNAPSHOT in %d ms without HTTP (CircuitOpen), own pending user -> 503 ANALYSIS_IN_PROGRESS",
                openMs);

        // ---- 실제 서버 재시작 → 30초 뒤 자연 HALF_OPEN(명시 전환 없음) → 허용 호출 성공 → CLOSED
        long pid = UVICORN.start();
        long waitStart = System.nanoTime();
        Thread.sleep(31_000);
        List<String> recovery = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Res r = api("GET", "/api/v1/me/forecast", null, token);
            recovery.add(r.status() + ":" + r.json().get("source").asString() + ":" + cb().getState());
            assertThat(r.json().get("source").asString()).isEqualTo("ANALYTICS");
        }
        assertThat(cb().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        rep("③ restarted uvicorn pid=%d, waited %d ms (natural OPEN→HALF_OPEN after 30 s), recovery=%s -> CLOSED", pid,
                (System.nanoTime() - waitStart) / 1_000_000, recovery);
        assertThat(UVICORN.alive()).isTrue();
    }

    // ================================================================== ④ 실제 relay 작업과 공개 API의 실제 HTTP 겹침

    private <T> T onRelayThread(ExecutorService relayThread, java.util.concurrent.Callable<T> task) throws Exception {
        return relayThread.submit(task).get(60, TimeUnit.SECONDS);
    }

    @Test
    void realRelayWorkOverlapsRealPublicRequestsWithTheSameContracts() throws Exception {
        ExecutorService relayThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "p67c-relay"));
        try {
            long u = seedUser("ov-u@example.com");
            String token = login("ov-u@example.com");
            long o = seedUser("ov-o@example.com");
            for (long x : new long[] {u, o}) {
                coverage(x, "2019-07-01", "2019-09-30");
                for (LocalDate d = LocalDate.parse("2019-07-01"); !d.isAfter(LocalDate.parse("2019-09-30")); d = d.plusDays(1)) {
                    insert(x, d, "Market", 15_000 + d.getDayOfMonth() * 7L + x, "VARIABLE");
                }
            }
            OutboxRelay relay = relay(client);
            List<String> evidence = new ArrayList<>();

            // ---- (a)(b) 다른 사용자 FORECAST, 자기 FORECAST: relay의 실제 HTTP와 공개 요청의 실제 HTTP를 barrier로 함께 출발시킨다
            for (long owner : new long[] {o, u}) {
                long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, owner);
                tx.executeWithoutResult(st -> recorder.record(owner, "TRANSACTION", owner, OutboxEventType.ForecastRequested,
                        Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicInteger arrivals = new AtomicInteger();
                List<Integer> openAtSend = new CopyOnWriteArrayList<>();
                List<String> statesAtSend = new CopyOnWriteArrayList<>();
                // 동시 구간에서는 barrier 앞의 DB 관찰을 끈다: 그 시점에 다른 작업자(relay 또는 API)가 자기 읽기 트랜잭션 안에 있을 수
                // 있어 보내는 쪽의 상태로 볼 수 없다(2026-12-02 첫 실행에서 1로 관찰). 대신 두 스레드가 barrier를 지난 뒤(둘 다 읽기
                // 트랜잭션을 끝내고 보내기 직전)에 다른 세션의 열린 트랜잭션 수를 센다. 송신 스레드 자신의 상태는 txActive로 직접 본다.
                REC.observeDb = false;
                REC.beforeSend = m -> {
                    if (m.equals("FORECAST") && arrivals.incrementAndGet() <= 2) {
                        try {
                            barrier.await(20, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        // 두 스레드가 동시에 관찰하므로 상대의 관찰 SELECT 자체(실행 중 = active, xact_start 있음)가 보일 수 있다
                        // (재실행에서 1로 관찰). HTTP를 기다리며 트랜잭션을 쥔 세션은 'idle in transaction'이므로 그것을 센다.
                        List<String> st = jdbcTemplate.queryForList("""
                                SELECT state || ':' || coalesce(left(query, 40), '') FROM pg_stat_activity
                                 WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()
                                   AND xact_start IS NOT NULL""", String.class);
                        statesAtSend.add(Thread.currentThread().getName() + "=" + st);
                        openAtSend.add((int) st.stream().filter(s -> s.startsWith("idle in transaction")).count());
                    }
                };
                int c0 = REC.calls.size();
                Future<Integer> relayed = relayThread.submit(() -> drain(relay));
                Res r = api("GET", "/api/v1/me/forecast", null, token);
                assertThat(relayed.get(60, TimeUnit.SECONDS)).isOne();
                REC.beforeSend = m -> { };
                assertThat(r.status()).as(r.body()).isEqualTo(200);
                assertThat(r.json().get("source").asString()).isEqualTo("ANALYTICS");
                List<RealAnalyticsSupport.Call> cs = callsSince(c0);
                RealAnalyticsSupport.Call rc = cs.stream().filter(c -> c.thread().equals("p67c-relay")).findFirst().orElseThrow();
                RealAnalyticsSupport.Call ac = cs.stream().filter(c -> c.thread().startsWith("http-nio")).findFirst().orElseThrow();
                assertThat(rc.startNanos() < ac.endNanos() && ac.startNanos() < rc.endNanos())
                        .as("relay HTTP [%d,%d] and API HTTP [%d,%d] overlap", rc.startNanos(), rc.endNanos(), ac.startNanos(),
                                ac.endNanos()).isTrue();
                assertCallsOutsideTransaction(cs, "overlap");
                assertThat(openAtSend).as("idle-in-transaction sessions after both passed the barrier %s", statesAtSend)
                        .hasSize(2).allSatisfy(n -> assertThat(n).isZero());
                rep("④ sessions with xact_start at send (after barrier): %s", statesAtSend);
                REC.observeDb = true;
                assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id = ? AND status = "
                        + "'PUBLISHED' AND event_type = 'ForecastRequested'", Integer.class, owner)).isOne();
                evidence.add(String.format("%s FORECAST relay %d-%d ms / API %d-%d ms (relative), API 200 ANALYTICS",
                        owner == u ? "own" : "other-user", 0, (rc.endNanos() - rc.startNanos()) / 1_000_000,
                        (ac.startNanos() - rc.startNanos()) / 1_000_000, (ac.endNanos() - rc.startNanos()) / 1_000_000));
            }

            // ---- (c) 자기 CLASSIFY를 실제 relay가 처리 중(HTTP 직전에 붙잡음) → 503, 놓으면 실제 CLASSIFY→ANOMALY→FORECAST로 해소 → 200
            Res created = postManual(token, UUID.randomUUID().toString(), "2019-10-14", "Bistro Cash", 23_000, "Restaurants");
            assertThat(created.status()).isEqualTo(201);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            REC.beforeSend = m -> {
                if (m.equals("CLASSIFY") && Thread.currentThread().getName().equals("p67c-relay") && held.getCount() == 1) {
                    held.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            int c0 = REC.calls.size();
            Future<Integer> relayed = relayThread.submit(() -> drain(relay));
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM outbox_events WHERE user_id = ? AND event_type = "
                    + "'ClassificationRequested'", String.class, u)).isEqualTo("PROCESSING");
            Res during = api("GET", "/api/v1/me/forecast", null, token);
            assertThat(during.status()).isEqualTo(503);
            assertThat(during.json().get("code").asString()).isEqualTo("ANALYSIS_IN_PROGRESS");
            assertThat(callsSince(c0).stream().filter(c -> c.thread().startsWith("http-nio")).count())
                    .as("no forecast HTTP while own analysis is in progress").isZero();
            release.countDown();
            int processed = relayed.get(60, TimeUnit.SECONDS);
            REC.beforeSend = m -> { };
            assertThat(jdbcTemplate.queryForList("SELECT event_type || ':' || status FROM outbox_events WHERE user_id = ? "
                    + "ORDER BY id", String.class, u)).allSatisfy(e -> assertThat(e).endsWith(":PUBLISHED"));
            Res after = api("GET", "/api/v1/me/forecast", null, token);
            assertThat(after.status()).as(after.body()).isEqualTo(200);
            assertThat(after.json().get("source").asString()).isEqualTo("ANALYTICS");
            assertCallsOutsideTransaction(callsSince(c0), "classify hold");
            evidence.add(String.format("own CLASSIFY held in PROCESSING -> API 503 ANALYSIS_IN_PROGRESS without HTTP; released -> "
                    + "real pipeline processed %d events (%s) -> API 200 ANALYTICS", processed,
                    callsSince(c0).stream().filter(c -> c.thread().equals("p67c-relay")).map(RealAnalyticsSupport.Call::method)
                            .toList()));
            // 사용자 격리: 다른 사용자의 요청 거래가 섞이지 않았다(각 사용자 거래 수 그대로)
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transactions WHERE user_id = ?", Integer.class, o))
                    .isEqualTo(92);
            rep("④ overlap: %s", evidence);
        } finally {
            REC.beforeSend = m -> { };
            relayThread.shutdownNow();
        }
    }
}
