package com.soloproject.backend.analysis.forecast;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.outbox.OutboxEventRecorder;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * P6-7a: 실제 Spring HTTP 클라이언트({@link HttpAnalyticsClient} → RestClient → JDK HttpClient)가 Analytics 요청을 보내는 순간
 * 그 송신 스레드에 Spring 트랜잭션이 없고 DB 트랜잭션도 열려 있지 않음을 확인한다. 운영 클라이언트·Provider는 바꾸지 않는다.
 * 관찰은 {@link AnalyticsSendProbe}(WireMock이 요청을 받은 순간 = 보낸 스레드가 응답을 기다리는 중).
 * 공개 예측 요청 경로(요청 스레드)와 relay FORECAST 단계 경로(호출 스레드) 둘 다 본다. 실제 FastAPI는 부르지 않는다.
 */
@Import(P6SqlRecorder.Config.class)
class AnalyticsSendThreadTransactionIntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/forecast";
    private static final ForecastTestSupport.FakeForecaster FAKE = new ForecastTestSupport.FakeForecaster();
    private static final WireMockServer SERVER = startServer();

    private static WireMockServer startServer() {
        WireMockServer s = new WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort().bindAddress("127.0.0.1").extensions(FAKE));
        s.start();
        return s;
    }

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.base-url", () -> "http://127.0.0.1:" + SERVER.port());
        registry.add("app.analytics.internal-token", () -> "fake-token-" + UUID.randomUUID());
        registry.add("app.analytics.retry.wait-duration", () -> "10ms");   // 재시도 대기만 줄임(횟수·조건은 그대로)
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop();
    }

    @Autowired private HttpAnalyticsClient analyticsClient;
    @Autowired private OutboxRelay relay;
    @Autowired private OutboxEventRecorder recorder;
    @Autowired private org.springframework.transaction.PlatformTransactionManager txManager;

    private final List<AnalyticsSendProbe.Observation> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void reset() {
        SERVER.resetAll();
        SERVER.stubFor(post(urlEqualTo(HttpAnalyticsClient.FORECASTS))
                .willReturn(aResponse().withTransformers(ForecastTestSupport.FakeForecaster.NAME)));
        FAKE.reset();
        FAKE.beforeRespond = n -> seen.add(AnalyticsSendProbe.observe(n, jdbcTemplate));
        analyticsClient.circuitBreaker().reset();
        P6SqlRecorder.on = false;
        P6SqlRecorder.EVENTS.clear();
    }

    @AfterEach
    void off() {
        P6SqlRecorder.on = false;
    }

    // ------------------------------------------------------------------ fixture (가짜 데이터만)

    private record Login(long userId, String token) {
    }

    /** 기준일 2019-10-15, 수집 07~09, 고정비·변동비·이상·미분류 (ForecastApiIntegrationTest.basicUser와 같은 규칙) */
    private Login basicUser(String email) {
        String token = signupVerifiedAndLogin(email, "Passw0rd!demo");
        long u = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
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
        return new Login(u, token);
    }

    private Res forecast(Login l) {
        return get(PATH, "Authorization", bearer(l.token()));
    }

    /** 다른 연결에서 버전을 올린다. 보낸 쪽이 users 잠금을 쥐고 있으면 lock_timeout으로 실패한다(잠금 미보유 증거) */
    private void bumpLedgerVersionElsewhere(long userId) {
        try (Connection c = dataSource.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);
            try (Statement st = c.createStatement()) {
                st.execute("SET lock_timeout = '2s'");
                st.executeUpdate("UPDATE users SET ledger_version = ledger_version + 1 WHERE id = " + userId);
                st.execute("RESET lock_timeout");
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertSentOutsideTransaction(AnalyticsSendProbe.Observation o, String threadPrefix,
                                                     boolean viaProvider) {
        assertThat(o.senders()).as("exactly one thread is inside HttpAnalyticsClient.send").hasSize(1);
        AnalyticsSendProbe.Sender s = o.senders().getFirst();
        assertThat(s.thread()).startsWith(threadPrefix);
        assertThat(s.transactionFrame()).as("Spring transaction boundary on the sending thread's stack").isFalse();
        assertThat(s.jdbcFrame()).as("JDBC on the sending thread's stack").isFalse();
        assertThat(viaProvider ? s.forecastProvider() : s.outboxRelay()).isTrue();
        assertThat(o.openTx()).as("DB sessions with an open transaction while waiting for HTTP").isEmpty();
    }

    /** 한 스레드의 기록에서 index 앞까지 트랜잭션 시작(autocommit 끔)과 끝(commit·rollback)의 수 */
    private static int[] txControl(List<P6SqlRecorder.Event> ev, String thread, int from, int to) {
        int begin = 0;
        int end = 0;
        for (int i = from; i < Math.min(to, ev.size()); i++) {
            P6SqlRecorder.Event e = ev.get(i);
            if (!e.thread().equals(thread)) {
                continue;
            }
            if (e.kind() == P6SqlRecorder.Kind.SET_AUTOCOMMIT_FALSE) {
                begin++;
            } else if (e.kind() == P6SqlRecorder.Kind.COMMIT || e.kind() == P6SqlRecorder.Kind.ROLLBACK) {
                end++;
            }
        }
        return new int[] {begin, end};
    }

    // ================================================================== 공개 예측 요청

    @Test
    void publicForecastSendsFromTheRequestThreadAfterTheReadTransactionEndsAndRevalidatesInANewOne() {
        Login l = basicUser("send@example.com");
        P6SqlRecorder.start();
        Res res = forecast(l);
        List<P6SqlRecorder.Event> ev = P6SqlRecorder.stop();

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.json().get("source").asString()).isEqualTo("ANALYTICS");
        assertThat(FAKE.calls.get()).isEqualTo(1);   // 실제 HTTP가 WireMock까지 도착
        assertThat(seen).hasSize(1);
        AnalyticsSendProbe.Observation o = seen.getFirst();
        assertSentOutsideTransaction(o, "http-nio", true);
        String thread = o.senders().getFirst().thread();
        // 송신 전: 입력 조회 트랜잭션이 시작되고 끝났다(열린 것 없음)
        int[] before = txControl(ev, thread, 0, o.recorderIndex());
        assertThat(before[0]).as("read transaction began before the send").isPositive();
        assertThat(before[1]).as("every transaction begun before the send had ended").isEqualTo(before[0]);
        // 응답 뒤: 새 읽기 트랜잭션에서 버전·분석 대기를 다시 확인하고 끝냈다
        int[] after = txControl(ev, thread, o.recorderIndex(), ev.size());
        assertThat(after[0]).as("revalidation transaction after the response").isPositive();
        assertThat(after[1]).isEqualTo(after[0]);
    }

    @Test
    void dataChangedDuringTheHttpWaitIsRecomputedOnceAndEachSendIsOutsideTransaction() {
        Login l = basicUser("changed@example.com");
        FAKE.beforeRespond = n -> {
            seen.add(AnalyticsSendProbe.observe(n, jdbcTemplate));
            if (n == 1) {
                bumpLedgerVersionElsewhere(l.userId());   // users 잠금을 보낸 쪽이 쥐고 있지 않으므로 바로 성공
            }
        };
        Res res = forecast(l);

        assertThat(res.status()).isEqualTo(200);
        assertThat(FAKE.calls.get()).isEqualTo(2);   // 버린 계산 1 + 다시 계산 1
        assertThat(FAKE.requests.get(1).get("ledger_version").longValue())
                .isEqualTo(FAKE.requests.get(0).get("ledger_version").longValue() + 1);
        assertThat(seen).hasSize(2).allSatisfy(o -> assertSentOutsideTransaction(o, "http-nio", true));
    }

    @Test
    void dataChangedOnBothComputationsReturns409DataChanged() {
        Login l = basicUser("changed2@example.com");
        FAKE.beforeRespond = n -> {
            seen.add(AnalyticsSendProbe.observe(n, jdbcTemplate));
            bumpLedgerVersionElsewhere(l.userId());
        };
        Res res = forecast(l);

        assertThat(res.status()).isEqualTo(409);
        assertThat(res.json().get("code").asString()).isEqualTo("DATA_CHANGED");
        assertThat(FAKE.calls.get()).isEqualTo(2);   // 최대 두 번만 계산
        assertThat(seen).hasSize(2).allSatisfy(o -> assertSentOutsideTransaction(o, "http-nio", true));
    }

    @Test
    void outageRetriesOutsideTransactionAndFallsBack() {
        Login l = basicUser("outage@example.com");
        FAKE.failCalls = Set.of(1, 2);
        Res res = forecast(l);

        assertThat(res.status()).isEqualTo(200);
        assertThat(res.json().get("source").asString()).isEqualTo("SIMPLE_AVERAGE");
        assertThat(res.json().get("degraded").asBoolean()).isTrue();
        assertThat(FAKE.calls.get()).isEqualTo(2);   // 일시 장애 1회 재시도, 폴백 뒤 다시 부르지 않음
        assertThat(seen).hasSize(2).allSatisfy(o -> assertSentOutsideTransaction(o, "http-nio", true));
    }

    // ================================================================== relay FORECAST 단계

    @Test
    void relayForecastStageSendsFromTheCallingThreadAfterTheClaimCommitted() {
        Login l = basicUser("relay@example.com");
        long v = jdbcTemplate.queryForObject("SELECT version FROM financial_profiles WHERE user_id = ?", Long.class,
                l.userId());
        new org.springframework.transaction.support.TransactionTemplate(txManager).execute(s -> recorder.record(l.userId(),
                "TRANSACTION", l.userId(), OutboxEventType.ForecastRequested,
                Map.of("trigger", "PROFILE_UPDATED", "profile_version", v)));
        P6SqlRecorder.start();
        relay.runOnce();   // 이 테스트 스레드가 relay 작업자 역할(선점·HTTP·저장이 모두 이 스레드)
        List<P6SqlRecorder.Event> ev = P6SqlRecorder.stop();

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("PUBLISHED");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM monthly_pattern_snapshots WHERE user_id = ?",
                Integer.class, l.userId())).isOne();
        assertThat(seen).hasSize(1);
        AnalyticsSendProbe.Observation o = seen.getFirst();
        assertSentOutsideTransaction(o, Thread.currentThread().getName(), false);
        int[] before = txControl(ev, Thread.currentThread().getName(), 0, o.recorderIndex());
        assertThat(before[0]).as("claim and input-read transactions before the send").isPositive();
        assertThat(before[1]).isEqualTo(before[0]);
        int[] after = txControl(ev, Thread.currentThread().getName(), o.recorderIndex(), ev.size());
        assertThat(after[0]).as("save transaction after the response").isPositive();
        assertThat(after[1]).isEqualTo(after[0]);
    }
}
