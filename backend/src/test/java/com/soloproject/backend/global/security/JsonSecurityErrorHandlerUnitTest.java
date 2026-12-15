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
import java.util.List;
import org.springframework.security.authorization.AuthorityAuthorizationDecision;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.web.RequestIdFilter;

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

    // ------------------------------------------------------------------ PX X6: 이메일 미인증 전용 거부

    @Test
    void x6EmailNotVerifiedDenialIs403EmailNotVerifiedInTheCommonFormat() throws Exception {
        MockHttpServletRequest request = request();
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "trace-x1");   // RequestIdFilter가 넣는 실제 속성 이름
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.handle(request, response, new AuthorizationDeniedException("Access Denied", EmailNotVerifiedDecision.INSTANCE));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        JsonNode body = body(response);
        assertThat(body.get("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(body.get("message").asString()).isEqualTo("이메일 인증이 필요합니다. 이메일 인증을 완료한 후 다시 이용해 주세요.");
        assertThat(body.get("traceId").asString()).isEqualTo("trace-x1");
        assertThat(body.has("timestamp")).isTrue();
        assertThat(body.has("errors")).isFalse();
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    @Test
    void x6OtherDenialsStay403Forbidden() throws Exception {
        for (AccessDeniedException e : new AccessDeniedException[] {
                new AccessDeniedException("denied"),
                new AuthorizationDeniedException("Access Denied"),
                new AuthorizationDeniedException("Access Denied", new AuthorizationDecision(false))}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            handler.handle(request(), response, e);
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(body(response).get("code").asString()).isEqualTo("FORBIDDEN");
            assertThat(body(response).get("message").asString()).isEqualTo("이 기능을 사용할 권한이 없습니다.");
        }
    }

    @Test
    void x6AuthenticationFailuresStay401EvenOnEmailVerifiedPaths() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/me/transactions");
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "trace-x6");   // RequestIdFilter가 넣는 실제 속성 이름
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.commence(request, response, new InsufficientAuthenticationException("none"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(body(response).get("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(body(response).get("traceId").asString()).isEqualTo("trace-x6");
    }
    /** X13 오류 문구 1-3: 관리자 API 역할 규칙(hasRole("ADMIN"))의 거부만 관리자 문구. 코드·상태·응답 형식은 그대로 */
    @Test
    void x13AdminRoleDenialIs403ForbiddenWithTheAdminMessage() throws Exception {
        MockHttpServletRequest request = request();
        request.setAttribute(RequestIdFilter.ATTRIBUTE, "trace-x1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.handle(request, response, new AuthorizationDeniedException("Access Denied",
                new AuthorityAuthorizationDecision(false, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))));
        assertThat(response.getStatus()).isEqualTo(403);
        JsonNode body = body(response);
        assertThat(body.get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(body.get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");
        assertThat(body.get("traceId").asString()).isEqualTo("trace-x1");
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    /** X13 오류 문구 1-3: 관리자 권한이 아닌 권한 거부·이메일 미인증 거부는 기존 문구 그대로 */
    @Test
    void x13NonAdminAuthorityDenialsKeepTheirMessages() throws Exception {
        MockHttpServletResponse other = new MockHttpServletResponse();
        handler.handle(request(), other, new AuthorizationDeniedException("Access Denied",
                new AuthorityAuthorizationDecision(false, List.of(new SimpleGrantedAuthority("ROLE_USER")))));
        assertThat(other.getStatus()).isEqualTo(403);
        assertThat(body(other).get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(body(other).get("message").asString()).isEqualTo("이 기능을 사용할 권한이 없습니다.");

        MockHttpServletResponse unverified = new MockHttpServletResponse();
        handler.handle(request(), unverified, new AuthorizationDeniedException("Access Denied", EmailNotVerifiedDecision.INSTANCE));
        assertThat(unverified.getStatus()).isEqualTo(403);
        assertThat(body(unverified).get("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(body(unverified).get("message").asString()).isNotEqualTo("관리자 권한이 필요한 기능입니다.");
    }
}
