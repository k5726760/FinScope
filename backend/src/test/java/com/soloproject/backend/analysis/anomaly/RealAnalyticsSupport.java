package com.soloproject.backend.analysis.anomaly;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.analytics.client.AnalyticsClient;
import com.soloproject.backend.analytics.client.HttpAnalyticsClient;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;

import tools.jackson.databind.json.JsonMapper;

/**
 * P6-7c 테스트 전용: 실제 loopback FastAPI(uvicorn) 실행과 Analytics 호출 기록.
 * <ul>
 *   <li>{@link Uvicorn}: {@code analytics/.venv}의 Python으로 {@code app.main:app}을 127.0.0.1의 빈 포트에 띄운다. 실행마다 임의 토큰,
 *       기존 {@code ANALYTICS_*} 환경 변수는 지운다. 같은 포트로 멈춤·재시작할 수 있다(장애 재현). 이 테스트가 띄운 프로세스와 그
 *       자식만 종료한다. P5 {@code PipelineEndToEndMeasurement}의 기동 방식과 같다.</li>
 *   <li>{@link Config}: 컨텍스트의 Analytics 클라이언트 빈({@code analyticsClient}, 운영 {@link HttpAnalyticsClient})을 같은 인터페이스의
 *       기록기로 감싼다. 운영 클라이언트·설정은 그대로이고 감싸는 객체는 호출을 그대로 넘긴다. 서킷브레이커는 원래 빈의 것을 쓴다.</li>
 *   <li>호출 기록: 호출한 스레드(= {@code HttpAnalyticsClient.send}를 실행할 스레드, 호출은 동기), 그 순간 Spring 트랜잭션 상태
 *       ({@link TransactionSynchronizationManager}를 같은 스레드에서 직접 읽음), 선택하면 같은 계정의 다른 DB 세션 중 트랜잭션이 열린
 *       수, 시작·끝 시각, 결과. 실제 소켓 입출력은 JDK HttpClient 내부 스레드가 하며 여기서는 관찰하지 않는다.</li>
 * </ul>
 */
final class RealAnalyticsSupport {

    private RealAnalyticsSupport() {
    }

    // ================================================================== uvicorn

    static final class Uvicorn {
        final int port;
        final String token = "p67c-" + UUID.randomUUID();
        private final Path log;
        private Process process;

        Uvicorn(Path log) {
            this.log = log;
            try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                port = s.getLocalPort();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + port;
        }

        synchronized long start() {
            try {
                File dir = new File("..", "analytics").getCanonicalFile();
                ProcessBuilder pb = new ProcessBuilder(new File(dir, ".venv/Scripts/python.exe").getPath(), "-m", "uvicorn",
                        "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(port), "--log-level", "warning");
                pb.directory(dir);
                pb.environment().keySet().removeIf(k -> k.startsWith("ANALYTICS_"));
                pb.environment().put("ANALYTICS_INTERNAL_TOKEN", token);
                Files.createDirectories(log.getParent());
                pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
                process = pb.start();
                HttpClient http = HttpClient.newHttpClient();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (System.nanoTime() < deadline) {
                    try {
                        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/internal/v1/health"))
                                .timeout(Duration.ofSeconds(1)).build(), HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() == 200) {
                            return process.pid();
                        }
                    } catch (java.io.IOException e) {
                        // 기동 중
                    }
                    Thread.sleep(200);
                }
                throw new IllegalStateException("uvicorn did not start");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        /** @return "pid alive=… descendantsAlive=…" */
        synchronized String stop() {
            if (process == null) {
                return "not started";
            }
            List<ProcessHandle> children = process.descendants().toList();
            children.forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    children.forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "pid=" + process.pid() + " alive=" + process.isAlive() + " descendantsAlive="
                    + children.stream().filter(ProcessHandle::isAlive).count();
        }

        synchronized boolean alive() {
            return process != null && process.isAlive();
        }

        synchronized long pid() {
            return process == null ? -1 : process.pid();
        }
    }

    // ================================================================== 호출 기록

    /** 호출 하나 */
    record Call(String method, String thread, boolean txActive, boolean txReadOnly, int otherOpenTx, long startNanos,
                long endNanos, String outcome, int requestBytes) {
        long millis() {
            return (endNanos - startNanos) / 1_000_000;
        }
    }

    /** 기록기 상태 (테스트가 켜고 끈다) */
    static final class Recorder {
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger count = new AtomicInteger();
        /** 호출마다 다른 DB 세션의 열린 트랜잭션 수를 센다 (지연이 늘어나므로 성능 측정에서는 끈다) */
        volatile boolean observeDb = true;
        /** 요청 JSON 크기를 잰다 (직렬화를 한 번 더 하므로 성능 측정의 대표 표본에서만) */
        volatile boolean measureBytes;
        /** 요청 JSON을 보관한다 (Python 단독 처리 시간을 같은 입력으로 재기 위해, 측정에서만) */
        volatile boolean captureBody;
        final Map<String, byte[]> lastBody = new java.util.concurrent.ConcurrentHashMap<>();
        /** 실제 HTTP를 보내기 직전에 부르는 훅 (latch·barrier로 겹침을 만든다) */
        volatile Consumer<String> beforeSend = m -> { };
        volatile HttpAnalyticsClient real;

        void reset() {
            calls.clear();
            count.set(0);
            observeDb = true;
            measureBytes = false;
            captureBody = false;
            lastBody.clear();
            beforeSend = m -> { };
        }
    }

    static final Recorder RECORDER = new Recorder();

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {

        @Bean
        static BeanPostProcessor realAnalyticsRecorder(ObjectProvider<JdbcTemplate> jdbc, ObjectProvider<JsonMapper> json) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof HttpAnalyticsClient real && name.equals("analyticsClient")) {
                        RECORDER.real = real;
                        return new Recording(real, jdbc, json);
                    }
                    return bean;
                }
            };
        }
    }

    /** 운영 클라이언트를 그대로 부르는 기록기 */
    static final class Recording implements AnalyticsClient {
        private final HttpAnalyticsClient real;
        private final ObjectProvider<JdbcTemplate> jdbc;
        private final ObjectProvider<JsonMapper> json;

        Recording(HttpAnalyticsClient real, ObjectProvider<JdbcTemplate> jdbc, ObjectProvider<JsonMapper> json) {
            this.real = real;
            this.jdbc = jdbc;
            this.json = json;
        }

        private <T> T record(String method, Object request, java.util.function.Supplier<T> call) {
            boolean active = TransactionSynchronizationManager.isActualTransactionActive();
            boolean readOnly = TransactionSynchronizationManager.isCurrentTransactionReadOnly();
            int open = -1;
            if (RECORDER.observeDb && !active) {
                Map<String, Object> r = jdbc.getObject().queryForMap("""
                        SELECT count(*) FILTER (WHERE xact_start IS NOT NULL) AS open FROM pg_stat_activity
                         WHERE datname = current_database() AND usename = current_user AND pid <> pg_backend_pid()""");
                open = ((Number) r.get("open")).intValue();
            }
            int bytes = -1;
            if (RECORDER.measureBytes || RECORDER.captureBody) {
                byte[] body = json.getObject().writeValueAsBytes(request);
                bytes = body.length;
                if (RECORDER.captureBody) {
                    RECORDER.lastBody.put(method, body);
                }
            }
            RECORDER.count.incrementAndGet();
            RECORDER.beforeSend.accept(method);
            long s = System.nanoTime();
            String outcome = "OK";
            try {
                return call.get();
            } catch (RuntimeException e) {
                outcome = e.getClass().getSimpleName();
                throw e;
            } finally {
                RECORDER.calls.add(new Call(method, Thread.currentThread().getName(), active, readOnly, open, s,
                        System.nanoTime(), outcome, bytes));
            }
        }

        @Override
        public ClassificationResponse classify(ClassificationRequest r) {
            return record("CLASSIFY", r, () -> real.classify(r));
        }

        @Override
        public AnomalyDetectionResponse detectAnomalies(AnomalyDetectionRequest r) {
            return record("ANOMALY", r, () -> real.detectAnomalies(r));
        }

        @Override
        public ForecastResponse forecast(ForecastRequest r) {
            return record("FORECAST", r, () -> real.forecast(r));
        }
    }
}
