package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.AnalyticsProperties;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;

/**
 * P5 5-9 전체 분석 파이프라인 실제 Python 검증 (선택 실행: {@code PIPELINE_E2E_MEASURE=true}일 때만, 기본 빌드에서는 스킵).
 * {@link PipelineScenarioSupport}와 같은 시나리오를 이 테스트가 띄운 loopback uvicorn(127.0.0.1, 빈 포트, 실행마다 만든 가짜 토큰,
 * 운영 timeout·재시도·서킷 값)으로 돈다. 실제 분류·판정·예측 결과를 테스트가 직접 계산한 독립 기대값(카테고리 규칙,
 * {@code FakeDetector.judge}, {@code ForecastOracle}, SPEC §3.F)과 비교한다. 가상 데이터만 쓰고 끝나면 uvicorn과 그 자식만 종료한다.
 * 결과: {@code build/reports/pipeline-e2e-measurement.txt}.
 */
class PipelineEndToEndMeasurement extends PipelineScenarioSupport {

    private static final Path REPORT = Path.of("build", "reports", "pipeline-e2e-measurement.txt");

    private final AtomicInteger httpCalls = new AtomicInteger();
    private final AtomicInteger txActive = new AtomicInteger();
    private int port;
    private String token;
    private Process uvicorn;

    @Override
    protected AnalyticsClient analytics() {
        HttpAnalyticsClient real = new HttpAnalyticsClient(new AnalyticsProperties("http://127.0.0.1:" + port, token,
                Duration.ofSeconds(1), Duration.ofSeconds(3),
                new AnalyticsProperties.CircuitBreakerSettings(20, 20, 50f, Duration.ofSeconds(30), 3),
                new AnalyticsProperties.RetrySettings(2, Duration.ofSeconds(1))), jsonMapper);      // 운영 값
        return new AnalyticsClient() {
            private void check() {
                httpCalls.incrementAndGet();
                if (TransactionSynchronizationManager.isActualTransactionActive()) {
                    txActive.incrementAndGet();
                }
            }

            @Override
            public ClassificationResponse classify(ClassificationRequest r) {
                check();
                return real.classify(r);
            }

            @Override
            public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
                check();
                return real.detectAnomalies(r);
            }

            @Override
            public ForecastResponse forecast(ForecastRequest r) {
                check();
                return real.forecast(r);
            }
        };
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PIPELINE_E2E_MEASURE", matches = "true")
    void measure() throws Exception {
        token = "measure-" + UUID.randomUUID();
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        long t0 = System.nanoTime();
        try {
            start();
            line("# pipeline e2e (real Python, fake data, soloproject_test, local uvicorn port=%d)", port);
            runScenario(phase -> { });
            line("httpCalls=%d transactionActiveDuringHttp=%d ms=%d", httpCalls.get(), txActive.get(),
                    (System.nanoTime() - t0) / 1_000_000);
            assertThat(httpCalls.get()).isPositive();
            assertThat(txActive.get()).isZero();
        } finally {
            if (uvicorn != null && uvicorn.isAlive()) {
                stop();
            }
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, String.join(System.lineSeparator(), report) + System.lineSeparator(),
                    StandardCharsets.UTF_8);
        }
    }

    private void start() throws Exception {
        File analyticsDir = new File("..", "analytics").getCanonicalFile();
        ProcessBuilder pb = new ProcessBuilder(new File(analyticsDir, ".venv/Scripts/python.exe").getPath(), "-m",
                "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port), "--log-level",
                "warning");
        pb.directory(analyticsDir);
        pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
        pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
        Path log = Path.of("build", "reports", "pipeline-e2e-uvicorn.log");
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
}
