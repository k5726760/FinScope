package com.soloproject.backend.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 HTTP(내장 서버, 임의 포트)로 API를 호출하는 통합 테스트 기반.
 * 필터(요청 ID, CORS, Security)까지 실제와 같은 경로로 검증한다. DB는 테스트 전용 DB만 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class HttpApiTest extends PostgresIntegrationTest {

    protected static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Value("${local.server.port}")
    private int port;

    protected record Res(int status, Map<String, String> headers, String body) {
        public JsonNode json() {
            return JSON.readTree(body);
        }

        public String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    protected Res get(String path, String... headers) {
        return send(HttpRequest.newBuilder(uri(path)).GET(), headers);
    }

    protected Res postJson(String path, String json, String... headers) {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)), headers);
    }

    protected Res putJson(String path, String json, String... headers) {
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)), headers);
    }

    protected Res patchJson(String path, String json, String... headers) {
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)), headers);
    }

    /** multipart/form-data: file 파트 하나(파일 이름·바이트)와 텍스트 파트들 (값이 null인 파트는 보내지 않는다) */
    protected Res postMultipart(String path, String fileName, byte[] file, Map<String, String> fields,
                                String... headers) {
        String boundary = "----soloTestBoundary" + java.util.UUID.randomUUID();
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        java.util.function.Consumer<String> w = s -> body.writeBytes(s.getBytes(StandardCharsets.UTF_8));
        fields.forEach((k, v) -> {
            if (v != null) {
                w.accept("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + k + "\"\r\n\r\n" + v + "\r\n");
            }
        });
        if (file != null) {
            w.accept("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName
                    + "\"\r\nContent-Type: text/csv\r\n\r\n");
            body.writeBytes(file);
            w.accept("\r\n");
        }
        w.accept("--" + boundary + "--\r\n");
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())), headers);
    }

    /**
     * PY Y2: 프로필 사진 등록용 PUT multipart (파트 이름 file). {@code file}이 null이면 파트 없이 보낸다. {@code chunked}면 길이를 모르는 스트림으로
     * 보내 {@code Content-Length} 없이(청크 전송) 간다.
     */
    protected Res putMultipartFile(String path, String fileName, String contentType, byte[] file, boolean chunked,
                                   String... headers) {
        String boundary = "----soloTestBoundary" + java.util.UUID.randomUUID();
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        java.util.function.Consumer<String> w = s -> body.writeBytes(s.getBytes(StandardCharsets.UTF_8));
        if (file != null) {
            w.accept("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName
                    + "\"\r\nContent-Type: " + contentType + "\r\n\r\n");
            body.writeBytes(file);
            w.accept("\r\n");
        }
        w.accept("--" + boundary + "--\r\n");
        return putRaw(path, "multipart/form-data; boundary=" + boundary, body.toByteArray(), chunked, headers);
    }

    /** PY Y2: 임의 본문 PUT ({@code chunked}면 Content-Length 없이) */
    protected Res putRaw(String path, String contentType, byte[] body, boolean chunked, String... headers) {
        HttpRequest.BodyPublisher publisher = chunked
                ? HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body))
                : HttpRequest.BodyPublishers.ofByteArray(body);
        return send(HttpRequest.newBuilder(uri(path)).header("Content-Type", contentType).PUT(publisher), headers);
    }

    /** PY Y2: 바이너리 응답 (사진 조회) */
    protected record BinaryRes(int status, Map<String, String> headers, byte[] body) {
        public String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    protected BinaryRes getBytes(String path, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        try {
            HttpResponse<byte[]> r = http.send(builder.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofByteArray());
            Map<String, String> h = new LinkedHashMap<>();
            r.headers().map().forEach((k, v) -> h.put(k.toLowerCase(), String.join(",", v)));
            return new BinaryRes(r.statusCode(), h, r.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    protected Res delete(String path, String... headers) {
        return send(HttpRequest.newBuilder(uri(path)).DELETE(), headers);
    }

    /** 값 목록을 JSON 객체로 (키, 값, 키, 값 ...). null 값도 그대로 넣는다. */
    protected static String json(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return JSON.writeValueAsString(m);
    }

    /** 같은 작업을 동시에 실행한다(시작 시점을 맞춤). */
    protected static <T> java.util.List<T> concurrently(int n, java.util.function.IntFunction<T> task) {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.List<java.util.concurrent.Future<T>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.apply(idx);
                }));
            }
            start.countDown();
            java.util.List<T> results = new java.util.ArrayList<>();
            for (java.util.concurrent.Future<T> f : futures) {
                results.add(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            return results;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdownNow();
        }
    }

    protected Res options(String path, String... headers) {
        return send(HttpRequest.newBuilder(uri(path)).method("OPTIONS", HttpRequest.BodyPublishers.noBody()), headers);
    }

    protected static String bearer(String token) {
        return "Bearer " + token;
    }

    /** 회원가입 후 로그인해 Access 토큰을 돌려준다. */
    protected String signupAndLogin(String email, String password) {
        Res signup = postJson("/api/v1/auth/signup", signupJson(email, password));
        if (signup.status() != 201) {
            throw new IllegalStateException("signup failed: " + signup.status() + " " + signup.body());
        }
        return postJson("/api/v1/auth/login", signupJson(email, password)).json().get("accessToken").asString();
    }

    /**
     * PX X6: 금융 API를 쓰는 테스트용. 회원가입·로그인은 {@link #signupAndLogin}(하위 클래스의 재정의 포함)을 그대로 거치고,
     * 그 뒤 TEST DB에서 그 사용자 한 명만 이메일 인증 완료로 표시한다({@link #markEmailVerified(String)}).
     * <p>
     * 운영 접근 제어는 그대로 동작한다: 다음 요청의 인증 조회가 바뀐 DB 값을 읽어 이메일 인증 검사를 통과할 뿐이다.
     * 인증 메일·토큰 소비·인증 확인 API·{@code TOKEN_CONFIRM_IP} 카운터는 건드리지 않는다. 이메일 인증 흐름 자체를 검증하는
     * 테스트는 이 도우미가 아니라 실제 인증 확인 API를 쓴다. 기본 {@link #signupAndLogin}은 미인증 사용자를 그대로 만든다.
     */
    protected String signupVerifiedAndLogin(String email, String password) {
        String token = signupAndLogin(email, password);
        markEmailVerified(email);
        return token;
    }

    /**
     * PX X6 테스트 전용: 정확히 그 이메일의 사용자 한 행만 이메일 인증 완료로 표시한다(이미 인증이면 기존 시각 유지).
     * token_version·비밀번호·역할·계정 토큰은 바꾸지 않는다. 바뀐 행이 정확히 1이 아니면 실패한다(일괄 갱신 없음).
     */
    protected void markEmailVerified(String email) {
        int updated = jdbcTemplate.update(
                "UPDATE users SET email_verified_at = COALESCE(email_verified_at, now()) WHERE email = ?", email);
        if (updated != 1) {
            throw new IllegalStateException("markEmailVerified expected exactly 1 row but updated " + updated);
        }
    }

    /** {@link #markEmailVerified(String)}와 같고 사용자 ID로 한 행만 갱신한다 */
    protected void markEmailVerified(long userId) {
        int updated = jdbcTemplate.update(
                "UPDATE users SET email_verified_at = COALESCE(email_verified_at, now()) WHERE id = ?", userId);
        if (updated != 1) {
            throw new IllegalStateException("markEmailVerified expected exactly 1 row but updated " + updated);
        }
    }

    protected static String signupJson(String email, String password) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("password", password);
        return JSON.writeValueAsString(body);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private Res send(HttpRequest.Builder builder, String... headers) {
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        try {
            HttpResponse<String> r = http.send(builder.timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, String> h = new LinkedHashMap<>();
            r.headers().map().forEach((k, v) -> h.put(k.toLowerCase(), String.join(",", v)));
            return new Res(r.statusCode(), h, r.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
