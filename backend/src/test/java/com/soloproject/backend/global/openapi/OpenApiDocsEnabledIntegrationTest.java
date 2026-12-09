package com.soloproject.backend.global.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * Swagger UI·OpenAPI 문서가 켜졌을 때(local 프로필과 같은 설정)의 문서 내용과 보안 동작.
 * 실제 HTTP + 테스트 전용 DB. 브라우저 화면 확인은 포함하지 않는다.
 */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class OpenApiDocsEnabledIntegrationTest extends HttpApiTest {

    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");

    private JsonNode docs() {
        Res res = get("/v3/api-docs");
        assertThat(res.status()).isEqualTo(200);
        return res.json();
    }

    private static JsonNode op(JsonNode docs, String path, String method) {
        JsonNode node = docs.get("paths").get(path);
        assertThat(node).as(path).isNotNull();
        assertThat(node.get(method)).as(method + " " + path).isNotNull();
        return node.get(method);
    }

    private static List<JsonNode> allOperations(JsonNode docs) {
        List<JsonNode> ops = new ArrayList<>();
        for (String path : docs.get("paths").propertyNames()) {
            JsonNode item = docs.get("paths").get(path);
            for (String m : item.propertyNames()) {
                if (HTTP_METHODS.contains(m)) {
                    ops.add(item.get(m));
                }
            }
        }
        return ops;
    }

    private static boolean secured(JsonNode op) {
        return op.has("security") && op.get("security").toString().contains(OpenApiConfig.BEARER);
    }

    private static JsonNode param(JsonNode op, String in, String name) {
        for (JsonNode p : op.path("parameters")) {
            if (p.get("in").asString().equals(in) && p.get("name").asString().equals(name)) {
                return p;
            }
        }
        return null;
    }

    @Test
    void docsAndSwaggerUiAreServedWithoutTokenWhenEnabled() {
        JsonNode docs = docs();
        assertThat(docs.get("openapi").asString()).startsWith("3.");

        Res ui = get("/swagger-ui/index.html");
        assertThat(ui.status()).isEqualTo(200);
        assertThat(ui.header("Content-Type")).contains("text/html");

        // Authorize에 넣은 JWT를 브라우저 저장소에 남기지 않는다
        JsonNode uiConfig = get("/v3/api-docs/swagger-config").json();
        assertThat(uiConfig.path("persistAuthorization").asBoolean(false)).isFalse();
    }

    @Test
    void documentsAllP0ToP2Endpoints() {
        JsonNode docs = docs();
        Map<String, List<String>> expected = Map.of(
                "/api/v1/auth/signup", List.of("post"),
                "/api/v1/auth/login", List.of("post"),
                "/api/v1/me", List.of("get"),
                "/api/v1/me/financial-profile", List.of("get", "put"),
                "/api/v1/me/transactions", List.of("get", "post"),
                "/api/v1/me/transactions/{transactionId}", List.of("get", "patch", "delete"),
                "/api/v1/me/transactions/{transactionId}/expense-type", List.of("patch"),
                "/api/v1/categories", List.of("get"));
        expected.forEach((path, methods) -> methods.forEach(m -> op(docs, path, m)));
    }

    /** P3: CSV 업로드 접수·상태·이력이 문서화되고 모두 JWT가 필요하며 오류는 공통 형식이다 */
    @Test
    void documentsP3ImportEndpoints() {
        JsonNode docs = docs();
        JsonNode upload = op(docs, "/api/v1/me/imports", "post");
        assertThat(secured(upload)).isTrue();
        assertThat(upload.get("requestBody").get("content").has("multipart/form-data")).isTrue();
        assertThat(upload.get("responses").has("202")).isTrue();
        assertThat(upload.get("responses").has("413")).isTrue();
        assertThat(upload.get("responses").get("409").get("content").get("application/json").get("schema")
                .get("$ref").asString()).endsWith("/ErrorResponse");
        assertThat(upload.toString()).contains("Idempotency-Key");
        assertThat(secured(op(docs, "/api/v1/me/imports", "get"))).isTrue();
        assertThat(secured(op(docs, "/api/v1/me/imports/{importId}", "get"))).isTrue();
        assertThat(docs.get("components").get("schemas").has("ImportView")).isTrue();
        assertThat(docs.get("components").get("schemas").has("ImportPage")).isTrue();
        assertThat(docs.get("components").get("schemas").get("ImportView").get("properties").has("warningCount")).isTrue();
        assertThat(docs.get("components").get("schemas").get("ImportView").get("properties").has("warnings")).isTrue();
    }

    @Test
    void bearerSchemeIsDefinedAndOnlyProtectedApisRequireIt() {
        JsonNode docs = docs();
        JsonNode scheme = docs.get("components").get("securitySchemes").get(OpenApiConfig.BEARER);
        assertThat(scheme.get("type").asString()).isEqualTo("http");
        assertThat(scheme.get("scheme").asString()).isEqualTo("bearer");
        assertThat(scheme.get("bearerFormat").asString()).isEqualTo("JWT");

        assertThat(secured(op(docs, "/api/v1/auth/signup", "post"))).isFalse();
        assertThat(secured(op(docs, "/api/v1/auth/login", "post"))).isFalse();
        assertThat(secured(op(docs, "/api/v1/categories", "get"))).isFalse();
        for (String[] pm : new String[][] {{"/api/v1/me", "get"}, {"/api/v1/me/financial-profile", "get"},
                {"/api/v1/me/financial-profile", "put"}, {"/api/v1/me/transactions", "get"},
                {"/api/v1/me/transactions", "post"}, {"/api/v1/me/transactions/{transactionId}", "patch"},
                {"/api/v1/me/transactions/{transactionId}", "delete"},
                {"/api/v1/me/transactions/{transactionId}/expense-type", "patch"}}) {
            assertThat(secured(op(docs, pm[0], pm[1]))).as(pm[1] + " " + pm[0]).isTrue();
        }
    }

    @Test
    void idempotencyIfMatchEtagAndCursorAreDocumented() {
        JsonNode docs = docs();
        JsonNode create = op(docs, "/api/v1/me/transactions", "post");
        assertThat(param(create, "header", "Idempotency-Key").get("required").asBoolean()).isTrue();

        for (String path : new String[] {"/api/v1/me/transactions/{transactionId}",
                "/api/v1/me/transactions/{transactionId}/expense-type"}) {
            assertThat(param(op(docs, path, "patch"), "header", "If-Match").get("required").asBoolean()).as(path).isTrue();
        }
        assertThat(param(op(docs, "/api/v1/me/financial-profile", "put"), "header", "If-Match")
                .path("required").asBoolean(false)).isFalse();
        assertThat(param(op(docs, "/api/v1/me/transactions/{transactionId}", "delete"), "header", "If-Match")
                .path("required").asBoolean(false)).isFalse();

        // 2026-12-03 P6-7d 개선 후보 6: If-Match 요청 헤더에는 고정 예시가 없고(Swagger 입력 칸 자동 채움 방지), 설명이 따옴표 사용법을 안내한다
        String[][] ifMatchOps = {{"/api/v1/me/financial-profile", "put"}, {"/api/v1/me/transactions/{transactionId}", "patch"},
                {"/api/v1/me/transactions/{transactionId}", "delete"},
                {"/api/v1/me/transactions/{transactionId}/expense-type", "patch"}};
        for (String[] pm : ifMatchOps) {
            JsonNode p = param(op(docs, pm[0], pm[1]), "header", "If-Match");
            assertThat(p.has("example")).as(pm[1] + " " + pm[0]).isFalse();
            assertThat(p.has("examples")).as(pm[1] + " " + pm[0]).isFalse();
            assertThat(p.path("schema").has("example")).as(pm[1] + " " + pm[0]).isFalse();
            assertThat(p.path("description").asString()).as(pm[1] + " " + pm[0]).contains("큰따옴표까지 그대로");
        }
        assertThat(param(op(docs, "/api/v1/me/financial-profile", "put"), "header", "If-Match")
                .path("description").asString()).contains("최초 생성: 비워 두세요");

        assertThat(op(docs, "/api/v1/me/transactions/{transactionId}", "get")
                .get("responses").get("200").get("headers").has("ETag")).isTrue();
        assertThat(op(docs, "/api/v1/me/financial-profile", "get")
                .get("responses").get("200").get("headers").has("ETag")).isTrue();

        JsonNode list = op(docs, "/api/v1/me/transactions", "get");
        for (String q : new String[] {"limit", "cursor", "from", "to", "txType", "expenseType", "category", "isAnomaly",
                "includeExcluded", "q"}) {
            assertThat(param(list, "query", q)).as(q).isNotNull();
        }
        // 인증 주체 파라미터(@AuthenticationPrincipal Jwt)는 문서에 노출되지 않는다
        assertThat(docs.get("paths").toString()).doesNotContain("\"name\":\"jwt\"");
    }

    @Test
    void errorResponsesUseCommonErrorSchema() {
        JsonNode docs = docs();
        JsonNode error = docs.get("components").get("schemas").get("ErrorResponse");
        assertThat(error.get("properties").propertyNames())
                .contains("code", "message", "timestamp", "traceId", "errors");
        assertThat(docs.get("components").get("schemas").propertyNames())
                .contains("SignupRequest", "LoginRequest", "TokenResponse", "UserResponse", "ProfileRequest",
                        "ProfileResponse", "CreateTransactionRequest", "TransactionView", "TransactionPage",
                        "CreateTransactionResponse", "PatchTransactionRequest", "ExpenseTypeResponse",
                        "CategoriesResponse");

        for (JsonNode op : allOperations(docs)) {
            JsonNode responses = op.get("responses");
            assertThat(responses.has("500")).as(op.path("summary").asString()).isTrue();
            if (secured(op)) {
                assertThat(responses.has("401")).as(op.path("summary").asString()).isTrue();
            }
            for (String code : responses.propertyNames()) {
                if (code.startsWith("4") || code.startsWith("5")) {
                    assertThat(responses.get(code).toString()).as(op.path("summary").asString() + " " + code)
                            .contains("#/components/schemas/ErrorResponse");
                }
            }
        }
        // 실패 상태 코드가 문서에 들어 있다
        assertThat(op(docs, "/api/v1/auth/signup", "post").get("responses").propertyNames()).contains("201", "400", "409");
        assertThat(op(docs, "/api/v1/auth/login", "post").get("responses").propertyNames()).contains("200", "401");
        assertThat(op(docs, "/api/v1/me/transactions/{transactionId}", "patch").get("responses").propertyNames())
                .contains("200", "400", "401", "404", "409");
    }

    @Test
    void businessApisStillRequireJwtWhileDocsAreOpen() {
        assertThat(get("/api/v1/me").status()).isEqualTo(401);
        assertThat(get("/api/v1/me/transactions").status()).isEqualTo(401);
        assertThat(get("/api/v1/me/financial-profile").status()).isEqualTo(401);
        assertThat(postJson("/api/v1/me/transactions", "{}").status()).isEqualTo(401);
        // 회원가입·로그인·카테고리는 기존처럼 인증 없이
        assertThat(postJson("/api/v1/auth/signup", signupJson("demo@example.com", "Passw0rd!demo")).status()).isEqualTo(201);
        assertThat(postJson("/api/v1/auth/login", signupJson("demo@example.com", "Passw0rd!demo")).status()).isEqualTo(200);
        assertThat(get("/api/v1/categories").status()).isEqualTo(200);
    }

    @Test
    void docsContainNoRealSecretsOrTokens() {
        String body = get("/v3/api-docs").body();
        assertThat(body).doesNotContain(TEST_JWT_SECRET, TEST_DB.password(), TEST_DB.username(), "eyJ");
    }

    /** 2026-12-03 P6-7d 개선 WU-A(D1 R2): 오류 항목에 선택 필드 message가 있고, 내부 유형(kind)은 문서에 없다 */
    @Test
    void fieldErrorSchemaHasTheOptionalKoreanMessageButNotTheInternalKind() {
        JsonNode props = docs().get("components").get("schemas").get("FieldErrorDetail").get("properties");
        assertThat(props.has("field")).isTrue();
        assertThat(props.has("reason")).isTrue();
        assertThat(props.has("message")).isTrue();
        assertThat(props.has("kind")).isFalse();
    }
}
