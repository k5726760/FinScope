package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/** OpenAPI 문서의 점검 503·400 설명과 프로젝트 소개가 실제 규칙과 같은지 확인한다 (2026-12-29) */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
class MaintenanceOpenApiContractIntegrationTest extends HttpApiTest {

    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");

    private JsonNode docs() {
        Res res = get("/v3/api-docs");
        assertThat(res.status()).isEqualTo(200);
        return res.json();
    }

    private static String description(JsonNode docs, String method, String path, String status) {
        return docs.get("paths").get(path).get(method).get("responses").path(status).path("description").asString("");
    }

    @Test
    void maintenance503IsDocumentedExactlyOnTheOperationsTheGateBlocks() {
        JsonNode paths = docs().get("paths");
        TreeSet<String> blocked = new TreeSet<>();
        TreeSet<String> documented = new TreeSet<>();
        for (String path : paths.propertyNames()) {
            for (String method : paths.get(path).propertyNames()) {
                if (!HTTP_METHODS.contains(method)) {
                    continue;
                }
                String name = method.toUpperCase() + " " + path;
                MockHttpServletRequest request = new MockHttpServletRequest(method.toUpperCase(), path.replaceAll("\\{[^}]+}", "1"));
                if (SecurityConfig.MAINTENANCE_ANONYMOUS_BLOCKED.matches(request)
                        || SecurityConfig.MAINTENANCE_AUTHENTICATED_BLOCKED.matches(request)) {
                    blocked.add(name);
                }
                String text = paths.get(path).get(method).get("responses").path("503").path("description").asString("");
                if (text.contains("SERVICE_MAINTENANCE") && text.contains("SERVICE_STATUS_UNAVAILABLE")) {
                    documented.add(name);
                    assertThat(text.split("SERVICE_MAINTENANCE", -1)).as(name + " 설명 중복").hasSize(2);
                }
            }
        }
        assertThat(blocked).hasSize(27);   // 회원가입 1 + /me 26
        assertThat(documented).isEqualTo(blocked);
        assertThat(documented).doesNotContain("GET /api/v1/me", "POST /api/v1/me/logout-all", "PUT /api/v1/me/password",
                "POST /api/v1/auth/login", "GET /api/v1/service-status", "PUT /api/v1/admin/service-mode");
    }

    @Test
    void existing503ReasonsAreKept() {
        JsonNode docs = docs();
        for (String[] op : new String[][] {{"get", "/api/v1/me/forecast"}, {"get", "/api/v1/me/runway"},
                {"post", "/api/v1/me/runway/simulations"}, {"post", "/api/v1/me/income-simulations"}, {"get", "/api/v1/me/budget/daily"}}) {
            assertThat(description(docs, op[0], op[1], "503")).as(op[1]).startsWith("ANALYSIS_IN_PROGRESS")
                    .contains(" / SERVICE_MAINTENANCE");
        }
        for (String[] op : new String[][] {{"patch", "/api/v1/me"}, {"put", "/api/v1/me/profile-image"},
                {"delete", "/api/v1/me/profile-image"}, {"post", "/api/v1/me/withdrawal"}}) {
            assertThat(description(docs, op[0], op[1], "503")).as(op[1]).contains("SERVICE_MAINTENANCE", "RESOURCE_BUSY");
        }
        for (String[] op : new String[][] {{"post", "/api/v1/me/logout-all"}, {"put", "/api/v1/me/password"},
                {"put", "/api/v1/admin/users/{userId}/role"}}) {
            assertThat(description(docs, op[0], op[1], "503")).as(op[1]).startsWith("RESOURCE_BUSY").doesNotContain("SERVICE_MAINTENANCE");
        }
    }

    @Test
    void documented400OnPathNumbersMatchesTheRealResponse() {
        JsonNode docs = docs();
        assertThat(description(docs, "get", "/api/v1/me/transactions/{transactionId}", "400")).startsWith("INVALID_REQUEST");
        assertThat(description(docs, "delete", "/api/v1/me/transactions/{transactionId}", "400")).startsWith("INVALID_REQUEST").contains("If-Match");
        assertThat(description(docs, "get", "/api/v1/me/imports/{importId}", "400")).startsWith("INVALID_REQUEST");

        String auth = "Bearer " + signupVerifiedAndLogin("docs400@example.com", "Passw0rd!demo");
        for (Res res : new Res[] {get("/api/v1/me/transactions/abc", "Authorization", auth),
                delete("/api/v1/me/transactions/abc", "Authorization", auth),
                delete("/api/v1/me/transactions/1", "Authorization", auth, "If-Match", "abc"),
                get("/api/v1/me/imports/abc", "Authorization", auth)}) {
            assertThat(res.status()).isEqualTo(400);
            assertThat(res.json().get("code").asString()).isEqualTo("INVALID_REQUEST");
        }
    }

    @Test
    void introductionDescribesTheCurrentProject() {
        JsonNode info = docs().get("info");
        assertThat(info.get("title").asString()).isEqualTo("FinScope API");
        assertThat(info.get("description").asString()).contains("CSV 업로드", "소비 분석", "잔액 전망", "관리자").doesNotContain("P0~P2");
    }
}
