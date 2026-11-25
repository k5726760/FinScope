package com.soloproject.backend.global.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

/**
 * 기본 설정(local 프로필 아님)에서는 Swagger UI·OpenAPI 문서가 노출되지 않는다.
 * 문서 경로는 인증 없이 열리지 않고(401), 인증해도 경로 자체가 없다(404).
 */
class OpenApiDocsDisabledIntegrationTest extends HttpApiTest {

    @Test
    void docsAreNotOpenWithoutToken() {
        for (String path : new String[] {"/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui/index.html",
                "/swagger-ui.html"}) {
            Res res = get(path);
            assertThat(res.status()).as(path).isEqualTo(401);
            assertThat(res.body()).as(path).doesNotContain("openapi");
        }
    }

    @Test
    void docsEndpointsDoNotExistEvenWithToken() {
        String token = signupAndLogin("demo@example.com", "Passw0rd!demo");
        for (String path : new String[] {"/v3/api-docs", "/swagger-ui/index.html"}) {
            Res res = get(path, "Authorization", bearer(token));
            assertThat(res.status()).as(path).isEqualTo(404);
            assertThat(res.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        }
    }
}
