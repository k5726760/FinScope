package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

import com.soloproject.backend.global.error.ErrorResponseFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 단위 테스트 (PX X1, SPEC §10.1 응답 구분): 보안 필터 단계 오류의 상태·코드. 401·403·500을 섞지 않는다.
 * 실제 필터 체인을 통한 확인은 통합 테스트(TokenVersionAuthIntegrationTest)에서 한다.
 */
class JsonSecurityErrorHandlerUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JsonSecurityErrorHandler handler = new JsonSecurityErrorHandler(
            new ErrorResponseFactory(Clock.fixed(Instant.parse("2026-12-10T01:00:00Z"), ZoneId.of("Asia/Seoul"))), JSON);

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/me");
        request.setAttribute("X-Request-Id", "trace-x1");
        return request;
    }

    private static JsonNode body(MockHttpServletResponse response) throws Exception {
        return JSON.readTree(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void invalidOrMissingTokenIs401() throws Exception {
        for (var e : new org.springframework.security.core.AuthenticationException[] {
                new InvalidBearerTokenException("invalid token"), new InsufficientAuthenticationException("none")}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            handler.onAuthenticationFailure(request(), response, e);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(body(response).get("code").asString()).isEqualTo("UNAUTHORIZED");
        }
    }

    @Test
    void otherAuthenticationServiceExceptionsKeepTheExisting401() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request(), response, new AuthenticationServiceException("decoder failure"));

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void roleDenialIs403Forbidden() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.handle(request(), response, new AccessDeniedException("denied"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(body(response).get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(body(response).has("errors")).isFalse();
    }

    @Test
    void lookupFailureIs500InCommonFormatWithoutInternalDetails() throws Exception {
        AuthUserLookupFailedException failure = new AuthUserLookupFailedException(
                new DataAccessResourceFailureException("SELECT id, role FROM users WHERE id = 7; user@example.com"));
        for (boolean viaEntryPoint : new boolean[] {false, true}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            if (viaEntryPoint) {
                handler.commence(request(), response, failure);
            } else {
                handler.onAuthenticationFailure(request(), response, failure);
            }
            assertThat(response.getStatus()).isEqualTo(500);
            assertThat(response.getContentType()).startsWith("application/json");
            String raw = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(body(response).get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(raw).doesNotContain("SELECT", "users", "user@example.com", "DataAccess", "lookup");
        }
    }
}
