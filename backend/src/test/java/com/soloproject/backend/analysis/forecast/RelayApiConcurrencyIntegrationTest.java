package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.TaskExecutionOutcome;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelayScheduler;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.ScheduledTaskProbe;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/**
 * P6-7a: 실제 relay 작업자(운영 {@link OutboxRelayScheduler}·전용 실행기·운영 처리기)와 실제 공개 HTTP 예측 요청이 같은 구간에서
 * 겹칠 때의 정합성, 그리고 relay와 공개 조회가 Analytics 서킷브레이커를 함께 쓰는 동작 (SPEC §1.3·§1.4·§3.0, API §5.1).
 * <p>
 * 겹침 증명: relay 작업자의 Analytics 요청을 WireMock에서 latch로 붙잡아 둔 채 공개 요청을 보내고, 공개 요청이 끝난 뒤에 놓는다.
 * 그 사이 {@link AnalyticsSendProbe}로 relay 작업자 스레드가 실제로 {@code HttpAnalyticsClient.send} 안에 있음을 확인한다.
 * <p>
 * 테스트 컨텍스트에서만: relay 활성(폴링 간격·첫 실행 지연 1시간 → 자동 tick 없이 테스트가 직접 polling), Analytics 읽기 제한 20초(붙잡는 동안 시간 초과 방지),
 * 재시도 대기 10ms. 운영 기본값(relay 꺼짐·읽기 3초·대기 1초)과 재시도 횟수·서킷 설정은 바꾸지 않는다. 실제 FastAPI는 부르지 않는다.
 */
@TestPropertySource(properties = {"app.outbox.relay.enabled=true", "app.outbox.relay.poll-interval=1h",
        "app.outbox.relay.initial-delay=1h"})
class RelayApiConcurrencyIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/forecast";
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final BlockingClassifier CLASSIFY = new BlockingClassifier();
    private static final WireMockServer SERVER = startServer();

    /** 분류 요청을 붙잡았다가 503(일시 장애)으로 답한다. 첫 요청만 붙잡는다 */
    static final class BlockingClassifier implements ResponseDefinitionTransformerV2 {
        static final String NAME = "blocking-classifier";
        volatile CountDownLatch received = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        void reset() {
            received = new CountDownLatch(1);
            release = new CountDownLatch(1);
            calls.set(0);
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
        public ResponseDefinition transform(ServeEvent e) {
            if (calls.incrementAndGet() == 1) {
                received.countDown();
                await(release);
            }
            return ResponseDefinitionBuilder.responseDefinition().withStatus(503).build();
        }
    }

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE, CLASSIFY));
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + UUID.randomUUID());
        registry.add("app.analytics.retry.wait-duration", () -> "10ms");
        registry.add("app.analytics.read-timeout", () -> "20s");
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop();
    }

    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private OutboxRelayScheduler scheduler;
    @Autowired private OutboxEventRecorder recorder;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private ApplicationContext context;

    private final List<AnalyticsSendProbe.Observation> seen = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch relayReceived;
    private volatile CountDownLatch relayRelease;

    /*
     * 실행 순서 (2026-12-08 정정): JUnit은 상위 클래스 PostgresIntegrationTest.guardAndCleanDatabase(@BeforeEach, 공통 TRUNCATE)를
     * 이 reset()보다 먼저 실행한다. 그래서 아래 waitIdle()은 TRUNCATE를 relay 작업자와 떼어 놓지 못한다. 2026-12-04 verify 1차의
     * 40P01은 이 TRUNCATE와 relay FORECAST 단계 읽기가 서로 막은 교착이었다(PostgreSQL 서버 로그로 확인, 설계 §17.18).
     * 지금은 initial-delay=1h로 컨텍스트 시작 직후의 자동 tick 자체가 없고(아래 등록 정보 테스트), 모든 polling은 테스트의 tick()이 한다.
     * waitIdle()은 앞 테스트가 남긴 작업자를 기다리는 확인으로 남긴다(@AfterEach도 기다린다).
     */
    @BeforeEach
    void reset() throws Exception {
        waitIdle();   // 앞 테스트의 작업자가 남아 있지 않게 (상위 클래스 TRUNCATE 뒤에 실행됨)
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.CLASSIFICATIONS))
                .willReturn(aResponse().withTransformers(BlockingClassifier.NAME)));
        FAKE.reset();
        CLASSIFY.reset();
        relayReceived = new CountDownLatch(1);
        relayRelease = new CountDownLatch(1);
        analyticsClient.circuitBreaker().reset();
    }

    @AfterEach
    void releaseAll() throws Exception {
        relayRelease.countDown();
        CLASSIFY.release.countDown();
        waitIdle();
        analyticsClient.circuitBreaker().reset();
    }

    // ------------------------------------------------------------------ helpers

    private static void await(CountDownLatch l) {
        try {
            if (!l.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void waitIdle() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (scheduler.activeWorkers() > 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("relay worker still active");
            }
            Thread.sleep(10);
        }
    }

    /** 다음 polling: 실행기가 받을 때까지 제출한다(P6-6b에서 확인한 계약: 거절·사용 중이면 다음 polling에서 다시 시도) */
    private void tick() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (scheduler.submitIdleWorkers() == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("relay tick was not accepted");
            }
            Thread.sleep(10);
        }
    }

    private record Login(long userId, String token) {
    }

    /** 기준일 2019-10-15, 수집 07~09, 거래 5건 (ForecastApiIntegrationTest.basicUser와 같은 규칙) */
    private Login basicUser(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        seedForecastData(u);
        return new Login(u, token);
    }

    /**
     * basicUser와 같은 회원가입·데이터 준비를 하되 로그인하지 않는다(PX X2). JWT를 쓰지 않는 사용자에게만 쓴다: 로그인은 DB를 바꾸지
     * 않으므로 결과 상태는 basicUser와 같고, 같은 루프백 IP의 로그인 한도(1분 10회)를 테스트 준비에 쓰지 않는다.
     */
    private long signedUpUserWithoutLogin(String email) {
        Res signup = postJson("/api/v1/auth/signup", signupJson(email, "Passw0rd!demo"));
        assertThat(signup.status()).as(signup.body()).isEqualTo(201);
        long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        seedForecastData(u);
        return u;
    }

    private void seedForecastData(long u) {
        jdbcTemplate.update("""
                INSERT INTO financial_profiles (user_id, current_balance, balance_as_of, pay_cycle, pay_amount, payday,
                    target_savings) VALUES (?, 1000000, DATE '2019-10-15', 'MONTHLY', 3000000, 25, 0)""", u);
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    period_start, period_end, exchange_rate)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, 'f.csv', 'COMPLETED', DATE '2019-07-01', DATE '2019-09-30', 1345)""",
                u, UUID.randomUUID().toString().replace("-", "").repeat(2));
        Object[][] rows = {{"2019-07-05", "Rent", 500_000L, "FIXED", false}, {"2019-09-05", "Rent", 520_000L, "FIXED", false},
            {"2019-08-10", "Food", 12_345L, "VARIABLE", false}, {"2019-08-11", "Party", 900_000L, "VARIABLE", true},
            {"2019-09-20", "Misc", 5_000L, "UNCLASSIFIED", false}};
        for (Object[] r : rows) {
            LocalDate d = LocalDate.parse((String) r[0]);
            String type = (String) r[3];
            boolean anomaly = (Boolean) r[4];
            jdbcTemplate.update("""
                    INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                        tx_type, category, expense_type, classification_reason, billing_day, is_anomaly, anomaly_reason,
                        anomaly_score, row_fingerprint)
                    VALUES (?, 'CSV', ?, ?, ?, ?, 'EXPENSE', 'Shopping', ?, ?, ?, ?, ?, ?, ?)""", u, d, r[1],
                    ((String) r[1]).toLowerCase(), r[2], type, "UNCLASSIFIED".equals(type) ? null : "DEFAULT",
                    "FIXED".equals(type) ? d.getDayOfMonth() : null, anomaly, anomaly ? "Z_SCORE" : null,
                    anomaly ? new java.math.BigDecimal("3.100") : null,
                    UUID.randomUUID().toString().replace("-", "").repeat(2));
        }
    }

    private long forecastEvent(long u) {
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, u);
        UUID id = new TransactionTemplate(txManager).execute(s -> recorder.record(u, "TRANSACTION", u,
                OutboxEventType.ForecastRequested, Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE event_id = ?", Long.class, id);
    }

    /** 다른 사용자 backlog: 사용자 n명에게 미래 재시도 분석 이벤트(PENDING)·DEAD·PUBLISHED (relay가 지금 선점하지 않음) */
    private void otherUsersBacklog(int n) {
        jdbcTemplate.update("""
                INSERT INTO users (email, password_hash, role)
                SELECT 'bk' || g || '@example.com', 'x', 'ROLE_USER' FROM generate_series(1, ?) g""", n);
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    next_retry_at, published_at, retry_count, last_error, dead_at)
                SELECT gen_random_uuid(), 'TRANSACTION', g, b.id,
                       CASE WHEN g % 2 = 0 THEN 'ClassificationRequested' ELSE 'AnomalyCheckRequested' END,
                       '{"trigger":"CSV_IMPORTED"}', s.st,
                       now() + interval '1 hour', CASE WHEN s.st = 'PUBLISHED' THEN now() END,
                       CASE WHEN s.st = 'DEAD' THEN 5 ELSE 0 END, CASE WHEN s.st = 'DEAD' THEN 'SERVER_ERROR:500' END,
                       CASE WHEN s.st = 'DEAD' THEN now() END
                  FROM users b CROSS JOIN generate_series(1, 5) g
                  CROSS JOIN LATERAL (SELECT CASE WHEN g <= 3 THEN 'PENDING' WHEN g = 4 THEN 'DEAD' ELSE 'PUBLISHED' END AS st) s
                 WHERE b.email LIKE 'bk%@example.com'""");
    }

    private Res forecast(Login l) {
        return get(PATH, "Authorization", bearer(l.token()));
    }

    private String status(long eventId) {
        return jdbcTemplate.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, eventId);
    }

    // ================================================================== ① FORECAST 단계와 공개 예측의 실제 겹침 + 다른 사용자 backlog

    /**
     * 2026-12-08 A안: 이 컨텍스트의 실제 등록 정보 — 운영과 같은 tick 작업 1개, 간격 1h, 첫 실행 지연 1h(테스트 설정),
     * 자동 실행 기록 없음. 그래서 relay 작업은 테스트의 명시적 polling(tick())으로만 시작된다.
     */
    @Test
    void automaticTickIsRegisteredWithTheTestInitialDelayAndNeverRanAutomatically() {
        FixedDelayTask task = ScheduledTaskProbe.fixedDelayTask(context, OutboxRelayScheduler.class, "tick");
        assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(1));
        assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofHours(1));
        assertThat(task.getLastExecutionOutcome().executionTime()).isNull();
        assertThat(task.getLastExecutionOutcome().status()).isEqualTo(TaskExecutionOutcome.Status.NONE);
    }

    @Test
    void ownForecastStageInFlightDoesNotBlockThePublicForecastAndOtherUsersBacklogDoesNotCause503() throws Exception {
        Login u = basicUser("u@example.com");
        otherUsersBacklog(50);   // 다른 사용자 50명 × (PENDING 3·DEAD 1·PUBLISHED 1)
        long ev = forecastEvent(u.userId());
        FAKE.beforeRespond = n -> {
            seen.add(AnalyticsSendProbe.observe(n, jdbcTemplate));
            if (n == 1) {
                relayReceived.countDown();
                await(relayRelease);   // relay 작업자의 Analytics 응답을 붙잡는다
            }
        };

        tick();
        await(relayReceived);
        // 겹침: relay 작업자가 지금 HTTP 응답을 기다리는 중이다
        assertThat(seen.getFirst().senders()).extracting(AnalyticsSendProbe.Sender::thread)
                .singleElement().asString().startsWith("outbox-relay-");
        assertThat(status(ev)).isEqualTo("PROCESSING");
        assertThat(scheduler.activeWorkers()).isOne();

        Res res = forecast(u);   // relay가 붙잡힌 동안 실제 공개 요청

        assertThat(res.status()).as(res.body()).isEqualTo(200);   // 자기 FORECAST 진행 중은 분석 대기가 아니다
        assertThat(res.json().get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(FAKE.calls.get()).isEqualTo(2);
        AnalyticsSendProbe.Observation api = seen.get(1);
        // 공개 요청이 WireMock에 도착한 순간 두 스레드(relay 작업자·요청 스레드)가 모두 send 안에 있었다
        assertThat(api.senders()).extracting(AnalyticsSendProbe.Sender::thread)
                .anySatisfy(t -> assertThat(t).startsWith("outbox-relay-"))
                .anySatisfy(t -> assertThat(t).startsWith("http-nio"));
        assertThat(api.senders()).allSatisfy(s -> assertThat(s.transactionFrame()).isFalse());
        assertThat(api.openTx()).isEmpty();
        assertThat(status(ev)).isEqualTo("PROCESSING");   // 공개 요청이 끝날 때까지 relay는 아직 붙잡혀 있다
        assertThat(scheduler.activeWorkers()).isOne();

        relayRelease.countDown();
        waitIdle();
        assertThat(status(ev)).isEqualTo("PUBLISHED");
        assertThat(jdbcTemplate.queryForObject("SELECT retry_count FROM outbox_events WHERE id = ?", Integer.class, ev))
                .isZero();   // 한 번만 처리
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?",
                Integer.class, u.userId())).isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'PROCESSING'",
                Integer.class)).isZero();
        assertThat(analyticsClient.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        // 다른 사용자 backlog는 relay가 건드리지 않았다(미래 재시도)
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events o JOIN users b ON b.id = o.user_id "
                + "WHERE b.email LIKE 'bk%@example.com' AND o.status = 'PENDING'", Integer.class)).isEqualTo(150);
    }

    // ================================================================== ② 자기 분석 작업이 relay에서 처리 중 → 503, 재시도 대기 → 503, 해소 → 200

    @Test
    void ownClassificationBeingProcessedByTheRelayReturns503UntilTheWaitResolves() throws Exception {
        Login u = basicUser("cls@example.com");
        // 실제 공개 수동 등록: 원장 변경 + ClassificationRequested (파이프라인 시작 이벤트 하나)
        Res created = postJson("/api/v1/me/transactions", json("transactedOn", "2019-09-28", "description", "시장",
                "amount", 23_000, "txType", "EXPENSE", "category", "Groceries"), "Authorization", bearer(u.token()),
                "Idempotency-Key", "cls-1");
        assertThat(created.status()).isEqualTo(201);
        long ev = jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE user_id = ? AND event_type = "
                + "'ClassificationRequested'", Long.class, u.userId());
        String ledgerBefore = jdbcTemplate.queryForObject("SELECT ledger_version || '/' || analysis_version FROM users "
                + "WHERE id = ?", String.class, u.userId());

        tick();
        await(CLASSIFY.received);
        assertThat(status(ev)).isEqualTo("PROCESSING");   // 실제 relay 작업자가 선점해 HTTP 대기 중

        Res during = forecast(u);
        assertThat(during.status()).as(during.body()).isEqualTo(503);
        assertThat(during.json().get("code").asString()).isEqualTo("ANALYSIS_IN_PROGRESS");
        assertThat(FAKE.calls.get()).isZero();   // 분석 대기면 예측 HTTP를 보내지 않는다
        assertThat(scheduler.activeWorkers()).isOne();   // 응답 시점에 relay는 아직 처리 중(겹침)

        CLASSIFY.release.countDown();
        waitIdle();
        // 503 두 번(1회 재시도) → 일시 장애 실패로 기록, 미래 재시도 예약
        assertThat(CLASSIFY.calls.get()).isEqualTo(2);
        assertThat(status(ev)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT retry_count FROM outbox_events WHERE id = ?", Integer.class, ev))
                .isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT next_retry_at > now() FROM outbox_events WHERE id = ?",
                Boolean.class, ev)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT ledger_version || '/' || analysis_version FROM users WHERE id = ?",
                String.class, u.userId())).isEqualTo(ledgerBefore);   // 실패한 분석은 버전을 바꾸지 않는다

        Res waiting = forecast(u);   // 미래 재시도 예약도 분석 대기
        assertThat(waiting.status()).isEqualTo(503);
        assertThat(waiting.json().get("code").asString()).isEqualTo("ANALYSIS_IN_PROGRESS");
        assertThat(FAKE.calls.get()).isZero();

        // 대기 해소(픽스처: 이벤트를 처리 완료로 표시) → 정상 응답
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED', published_at = now(), next_retry_at = now(), "
                + "last_error = NULL WHERE id = ?", ev);
        Res after = forecast(u);
        assertThat(after.status()).as(after.body()).isEqualTo(200);
        assertThat(after.json().get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(FAKE.calls.get()).isOne();
        assertThat(analyticsClient.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    // ================================================================== ②-b 공개 예측 HTTP 대기 중 실제 프로필 수정 → 재계산, 이어서 relay가 그 이벤트 처리

    @Test
    void profileUpdateDuringThePublicForecastWaitIsRecomputedAndTheRelayThenRefreshesTheSnapshot() throws Exception {
        Login u = basicUser("ver@example.com");
        CountDownLatch apiReceived = new CountDownLatch(1);
        CountDownLatch apiRelease = new CountDownLatch(1);
        FAKE.beforeRespond = n -> {
            seen.add(AnalyticsSendProbe.observe(n, jdbcTemplate));
            if (n == 1) {
                apiReceived.countDown();
                await(apiRelease);
            }
        };
        java.util.concurrent.CompletableFuture<Res> api = java.util.concurrent.CompletableFuture.supplyAsync(() -> forecast(u));
        await(apiReceived);
        // 공개 예측이 응답을 기다리는 동안 실제 공개 프로필 수정(같은 사용자): 잠금 대기 없이 끝나야 한다
        String etag = get("/api/v1/me/financial-profile", "Authorization", bearer(u.token())).header("ETag");
        Res put = putJson("/api/v1/me/financial-profile", json("currentBalance", 1_000_000, "balanceAsOf", "2019-10-15",
                "payCycle", "MONTHLY", "payAmount", 3_100_000, "payday", 25, "targetSavings", 0),
                "Authorization", bearer(u.token()), "If-Match", etag);
        assertThat(put.status()).isEqualTo(200);
        assertThat(api).isNotDone();   // 수정이 끝날 때까지 공개 예측은 아직 HTTP 대기 중(겹침)
        apiRelease.countDown();
        Res res = api.get(20, TimeUnit.SECONDS);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(FAKE.calls.get()).isEqualTo(2);   // 프로필 버전이 바뀌어 한 번 다시 계산
        assertThat(FAKE.requests.get(1).get("profile_version").longValue())
                .isEqualTo(FAKE.requests.get(0).get("profile_version").longValue() + 1);
        assertThat(seen).allSatisfy(o -> assertThat(o.senders()).allSatisfy(s -> assertThat(s.transactionFrame()).isFalse()));
        // 프로필 수정이 기록한 ForecastRequested를 relay가 처리해 새 버전 스냅샷을 만든다
        long ev = jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE user_id = ? AND event_type = "
                + "'ForecastRequested'", Long.class, u.userId());
        tick();
        waitIdle();
        assertThat(status(ev)).isEqualTo("PUBLISHED");
        assertThat(FAKE.calls.get()).isEqualTo(3);
        assertThat(jdbcTemplate.queryForObject("SELECT profile_version FROM monthly_pattern_snapshots WHERE user_id = ?",
                Long.class, u.userId())).isEqualTo(jdbcTemplate.queryForObject(
                        "SELECT version FROM financial_profiles WHERE user_id = ?", Long.class, u.userId()));
    }

    // ================================================================== ③ 서킷브레이커 공유

    @Test
    void relayFailuresOpenTheSharedCircuitAndThePublicForecastFallsBackWithoutHttpUntilRecovery() throws Exception {
        // 구조: Analytics 클라이언트 빈은 하나이고 relay 처리기와 공개 예측이 같은 인스턴스(같은 서킷)를 쓴다
        assertThat(context.getBeansOfType(AnalyticsClient.class)).hasSize(1);
        CircuitBreaker cb = analyticsClient.circuitBreaker();
        Login u = basicUser("viewer@example.com");
        Login waiting = basicUser("waiting@example.com");
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    next_retry_at) VALUES (gen_random_uuid(), 'TRANSACTION', 1, ?, 'ClassificationRequested',
                    '{"trigger":"MANUAL_CREATED","transaction_ids":[1]}', 'PENDING', now() + interval '1 hour')""",
                waiting.userId());
        // relay만 실패시킨다: 다른 사용자 10명의 FORECAST 이벤트 × HTTP 2회(재시도) = 서킷 최소 호출 20건 모두 5xx
        List<Long> failing = new java.util.ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            long o = signedUpUserWithoutLogin("o" + i + "@example.com");   // 토큰을 쓰지 않는다
            failing.add(forecastEvent(o));
        }
        FAKE.statusOverride = 500;
        FAKE.errorCode = "INTERNAL_ERROR";
        tick();
        waitIdle();
        assertThat(FAKE.calls.get()).isEqualTo(20);
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        for (long e : failing) {
            assertThat(status(e)).isEqualTo("PENDING");   // 실패로 기록, 백오프 뒤 재시도
        }

        // 공개 예측: 같은 서킷이 OPEN → HTTP 없이 폴백
        FAKE.statusOverride = 0;
        Res res = forecast(u);
        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(res.json().get("source").asString()).isNotEqualTo("ANALYTICS");
        assertThat(res.json().get("degraded").asBoolean()).isTrue();
        assertThat(res.json().get("fallbackReason").asString()).isEqualTo("ANALYTICS_OUTAGE");
        assertThat(FAKE.calls.get()).isEqualTo(20);   // 서킷 OPEN: 보내지 않음
        // 분석 대기가 폴백보다 먼저: 자기 분석 대기면 서킷 OPEN이어도 503
        Res pending = forecast(waiting);
        assertThat(pending.status()).isEqualTo(503);
        assertThat(pending.json().get("code").asString()).isEqualTo("ANALYSIS_IN_PROGRESS");

        // relay도 서킷 OPEN이면 보내지 않고 반납한다(실패 횟수에 넣지 않음)
        long late = forecastEvent(basicUser("late@example.com").userId());
        tick();
        waitIdle();
        assertThat(FAKE.calls.get()).isEqualTo(20);
        assertThat(status(late)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT retry_count FROM outbox_events WHERE id = ?", Integer.class, late))
                .isZero();

        // 복구: HALF_OPEN(대기 30초 대신 명시 전환) → 허용 호출 3건 성공 → CLOSED, 공개 예측은 다시 ANALYTICS
        cb.transitionToHalfOpenState();
        for (int i = 0; i < 3; i++) {
            Res ok = forecast(u);
            assertThat(ok.status()).isEqualTo(200);
            assertThat(ok.json().get("source").asString()).isEqualTo("ANALYTICS");
        }
        assertThat(FAKE.calls.get()).isEqualTo(23);
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
