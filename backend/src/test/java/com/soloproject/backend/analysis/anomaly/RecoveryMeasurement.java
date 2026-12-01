package com.soloproject.backend.analysis.anomaly;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analysis.classify.ClassificationConfig;
import com.soloproject.backend.analysis.classify.ClassificationStageHandler;
import com.soloproject.backend.analysis.forecast.ForecastConfig;
import com.soloproject.backend.analysis.forecast.ForecastStageHandler;
import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;
import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.outbox.OutboxFailurePolicy;
import com.soloproject.backend.outbox.OutboxRelay;
import com.soloproject.backend.outbox.StageHandler;
import com.soloproject.backend.recovery.RecoveryRepository;

/**
 * DEAD 복구 실제 Python 검증 (P5 5-8, 선택 실행: {@code RECOVERY_MEASURE=true}일 때만). 정확성 확인용 기록이다.
 * <ul>
 *   <li>DB: 테스트 전용 {@code soloproject_test}, 가상 거래만. 만든 사용자는 끝나면 지운다. 실제 D1 데이터는 쓰지 않는다.</li>
 *   <li>Analytics: 이 테스트가 띄운 uvicorn 자식 프로세스만(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰). 장애는 그 프로세스를
 *       실제로 멈춰 만든다(DEAD 행을 직접 넣지 않는다). 운영 timeout·재시도 값을 쓰고, 재시도·복구 대기는 테스트 Clock으로만 넘긴다.</li>
 *   <li>CLASSIFY·ANOMALY·FORECAST 각각: 그 단계에서 실제 연결 실패 → relay 실패 정책으로 DEAD → uvicorn 재시작 → 스윕 → 같은 단계부터
 *       재개 → 복구 행 COMPLETED/SAVED → 같은 데이터를 장애 없이 처리한 대조 사용자와 분류·판정·스냅샷 일치 → 반복 스윕에 새 이벤트 없음.</li>
 *   <li>서킷 OPEN 반납은 실패로 세지 않는다(retry_count 그대로). HTTP 중 DB 트랜잭션이 없는지 매 호출 확인한다.</li>
 * </ul>
 * 결과: {@code build/reports/recovery-measurement.txt}.
 */
class RecoveryMeasurement extends RecoveryTestSupport {

    private static final Path REPORT = Path.of("build", "reports", "recovery-measurement.txt");
    private final StringBuilder out = new StringBuilder();
    private final List<Long> created = new ArrayList<>();
    private final AtomicInteger txActive = new AtomicInteger();
    private int port;
    private String token;
    private Process uvicorn;

    @Test
    @EnabledIfEnvironmentVariable(named = "RECOVERY_MEASURE", matches = "true")
    void measure() throws Exception {
        token = "measure-" + UUID.randomUUID();
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        try {
            start();
            line("# recovery measurement (fake data, soloproject_test, local uvicorn port=%d)", port);
            for (OutboxEventType stage : List.of(OutboxEventType.ClassificationRequested,
                    OutboxEventType.AnomalyCheckRequested, OutboxEventType.ForecastRequested)) {
                scenario(stage);
            }
            line("transactionActiveDuringHttp=%d", txActive.get());
        } finally {
            if (uvicorn != null && uvicorn.isAlive()) {
                stop();
            }
            for (long u : created) {
                jdbcTemplate.update("DELETE FROM users WHERE id = ?", u);
            }
            line("cleanup: usersDeleted=%d remainingUsers=%d", created.size(),
                    jdbcTemplate.queryForObject("SELECT count(*) FROM users", Integer.class));
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, out.toString(), StandardCharsets.UTF_8);
        }
    }

    // ================================================================== 시나리오

    private HttpAnalyticsClient real() {
        return new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + port, token, Duration.ofSeconds(1),
                Duration.ofSeconds(3), new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), jsonMapper);   // 운영 값
    }

    /** 트랜잭션 안 호출 여부를 매번 확인하는 위임 */
    private AnalyticsClient checked(AnalyticsClient c) {
        return new AnalyticsClient() {
            private void check() {
                if (TransactionSynchronizationManager.isActualTransactionActive()) {
                    txActive.incrementAndGet();
                }
            }

            @Override
            public ClassificationResponse classify(ClassificationRequest r) {
                check();
                return c.classify(r);
            }

            @Override
            public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
                check();
                return c.detectAnomalies(r);
            }

            @Override
            public ForecastResponse forecast(ForecastRequest r) {
                check();
                return c.forecast(r);
            }
        };
    }

    private OutboxRelay relay(AnalyticsClient c, OutboxEventType... only) {
        List<StageHandler<?, ?>> handlers = new ArrayList<>();
        List<OutboxEventType> types = only.length == 0 ? List.of(OutboxEventType.values()) : List.of(only);
        if (types.contains(OutboxEventType.ClassificationRequested)) {
            handlers.add(new ClassificationStageHandler(classificationReader, classificationWriter, c,
                    new ClassificationConfig.Limits(500, 2000), clock));
        }
        if (types.contains(OutboxEventType.AnomalyCheckRequested)) {
            handlers.add(new AnomalyStageHandler(reader, writer, c, new AnomalyConfig.Limits(200, 5000, 200_000), clock));
        }
        if (types.contains(OutboxEventType.ForecastRequested)) {
            handlers.add(new ForecastStageHandler(forecastReader, forecastWriter, pendingAnalysis, c,
                    new ForecastConfig.Limits(50_000, 25_000_000), jsonMapper));
        }
        return new OutboxRelay(repository, recorder, new OutboxFailurePolicy(props, () -> 0), props, handlers,
                transactionManager, outcomeRecorder);
    }

    /** 같은 가상 데이터 (분류 전 UNCLASSIFIED): 반복 결제 3개월 + 변동비 + 이상 후보 */
    private long dataUser(String tag) {
        long u = user("rm-" + tag + "-" + UUID.randomUUID() + "@example.com");
        created.add(u);
        profile(u, "2019-10-15");
        importBatch(u);
        List<Long> ids = new ArrayList<>();
        for (int m = 7; m <= 9; m++) {
            ids.add(rawRow(u, LocalDate.of(2019, m, 5), "Netflix", "Television", 13_500));
        }
        for (int i = 0; i < 40; i++) {
            ids.add(rawRow(u, LocalDate.of(2019, 7, 1).plusDays(i * 2L), "Market" + (i % 5), "Groceries",
                    8_000 + (i * 137L) % 9_000));
        }
        ids.add(rawRow(u, LocalDate.of(2019, 9, 25), "Market1", "Groceries", 400_000));
        record(u, OutboxEventType.ClassificationRequested, Map.of("trigger", "MANUAL_CREATED", "transaction_ids", ids,
                "affected", List.of(affected("Groceries", "2019-07-01"), affected("Television", "2019-07-05")),
                "classification_affected", List.of(Map.of("normalized_description", "netflix", "date", "2019-07-05"),
                        Map.of("normalized_description", "market1", "date", "2019-07-01"))));
        return u;
    }

    private long rawRow(long u, LocalDate d, String desc, String category, long amount) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO transactions (user_id, source, transacted_on, description, normalized_description, amount_krw,
                    tx_type, category, expense_type, row_fingerprint)
                VALUES (?, 'MANUAL', ?, ?, ?, ?, 'EXPENSE', ?, 'UNCLASSIFIED', ?) RETURNING id""", Long.class, u, d, desc,
                desc.toLowerCase(), amount, category, UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    private long pendingOf(long u, OutboxEventType type) {
        return jdbcTemplate.queryForObject("SELECT id FROM outbox_events WHERE user_id = ? AND event_type = ? "
                + "AND status = 'PENDING' ORDER BY id DESC LIMIT 1", Long.class, u, type.name());
    }

    private String analysisState(long u) {
        return jdbcTemplate.queryForList("""
                SELECT expense_type || ':' || COALESCE(classification_reason, '-') || ':' || is_anomaly || ':'
                       || COALESCE(anomaly_reason, '-') FROM transactions WHERE user_id = ? ORDER BY transacted_on,
                       normalized_description, amount_krw""", String.class, u).toString()
                + jdbcTemplate.queryForList("""
                SELECT target_month || ':' || predicted_monthly_expense || ':' || long_term_monthly_expense || ':'
                       || fixed_monthly_total || ':' || variable_daily_average || ':' || anomaly_total || ':' || coverage_ratio
                       || ':' || low_confidence || ':' || fixed_schedule::text FROM monthly_pattern_snapshots
                 WHERE user_id = ?""", String.class, u);
    }

    private void scenario(OutboxEventType failing) throws Exception {
        long t0 = System.nanoTime();
        AnalyticsClient c = checked(real());
        long control = dataUser("control-" + failing);
        drainAll(relay(c));                                                              // 장애 없는 대조
        long u = dataUser("failed-" + failing);
        // 실패 단계 앞까지 정상 처리
        if (failing != OutboxEventType.ClassificationRequested) {
            relay(c, OutboxEventType.ClassificationRequested).runOnce();
        }
        if (failing == OutboxEventType.ForecastRequested) {
            relay(c, OutboxEventType.AnomalyCheckRequested).runOnce();
        }
        long target = pendingOf(u, failing);
        stop();                                                                          // 실제 장애
        HttpAnalyticsClient down = real();
        OutboxRelay failingRelay = relay(checked(down), failing);
        down.circuitBreaker().transitionToOpenState();                                   // 서킷 OPEN 반납은 실패가 아니다
        failingRelay.runOnce();
        String afterOpen = status(target) + " retry=" + retryCount(target) + " last=" + lastError(target);
        down.circuitBreaker().reset();
        runUntilDead(failingRelay, target);
        String deadError = lastError(target);
        start();
        UUID root = eventId(target);
        sweepOnce();
        clock.set(row(root).nextAttemptAt());
        sweepOnce();
        long first = chain(root).getFirst();
        String resumedType = jdbcTemplate.queryForObject("SELECT event_type FROM outbox_events WHERE id = ?", String.class,
                first);
        drainAll(relay(checked(real())));
        RecoveryRepository.Row r = row(root);
        boolean same = analysisState(u).equals(analysisState(control));
        int events = count("SELECT count(*) FROM outbox_events");
        clock.advance(Duration.ofDays(2));
        sweepOnce();
        boolean noRepeat = count("SELECT count(*) FROM outbox_events") == events;
        line("scenario=%s circuitOpenRelease=[%s] deadError=%s resumedFrom=%s matches=%s status=%s result=%s attempt=%d "
                        + "rootRecovered=%s sameAsControl=%s noRepeatAfterCompletion=%s ms=%d", failing, afterOpen, deadError,
                resumedType, resumedType.equals(failing.name()), r.status(), r.forecastResult(), r.attempt(),
                r.rootRecoveredAt() != null, same, noRepeat, (System.nanoTime() - t0) / 1_000_000);
    }

    // ================================================================== uvicorn

    private void start() throws Exception {
        File analytics = new File("..", "analytics").getCanonicalFile();
        ProcessBuilder pb = new ProcessBuilder(new File(analytics, ".venv/Scripts/python.exe").getPath(), "-m", "uvicorn",
                "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port), "--log-level", "warning");
        pb.directory(analytics);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "recovery-measurement-uvicorn.log");
        Files.createDirectories(log.getParent());
        pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        uvicorn = pb.start();
        HttpClient http = HttpClient.newHttpClient();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/internal/v1/health")).timeout(Duration.ofSeconds(1)).build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    line("uvicorn started pid=%d", uvicorn.pid());
                    return;
                }
            } catch (java.io.IOException e) {
                // 기동 중
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("uvicorn did not start");
    }

    private void stop() throws InterruptedException {
        List<ProcessHandle> children = uvicorn.descendants().toList();
        children.forEach(ProcessHandle::destroy);
        uvicorn.destroy();
        if (!uvicorn.waitFor(10, TimeUnit.SECONDS)) {
            children.forEach(ProcessHandle::destroyForcibly);
            uvicorn.destroyForcibly();
            uvicorn.waitFor(10, TimeUnit.SECONDS);
        }
        line("uvicorn stopped pid=%d alive=%s descendantsAlive=%d", uvicorn.pid(), uvicorn.isAlive(),
                children.stream().filter(ProcessHandle::isAlive).count());
    }

    private void line(String fmt, Object... args) {
        String s = String.format(fmt, args);
        out.append(s).append(System.lineSeparator());
        System.out.println(s);
    }
}
