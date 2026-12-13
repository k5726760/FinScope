package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.security.JsonSecurityErrorHandler;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 점검 차단 필터 (PX X9). 차단 대상이 아닌 요청은 상태를 조회하지 않고 지나가며, 토큰 없는 /me 요청은 판정하지 않고 넘긴다(인가 단계가 401).
 * 실제 SecurityConfig 매처와 필터 순서는 통합 테스트가 확인한다.
 */
class MaintenanceGateFilterUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AtomicInteger lookups = new AtomicInteger();
    private volatile Optional<ServiceModeRow> row = Optional.of(new ServiceModeRow(true, "점검", NOW.plusSeconds(90), 1L, NOW, 1));
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final ServiceModeCache cache = new ServiceModeCache(() -> {
        lookups.incrementAndGet();
        return row;
    }, clock);
    private final MaintenanceGateFilter filter = new MaintenanceGateFilter(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/signup"),
            PathPatternRequestMatcher.withDefaults().matcher("/api/v1/me/transactions/**"),
            cache, new JsonSecurityErrorHandler(new ErrorResponseFactory(clock), JSON), clock);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse run(String method, String path) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(new MockHttpServletRequest(method, path), res, chain);
        if (chain.getRequest() != null) {
            res.setStatus(299);   // 다음 단계로 넘어갔다는 표시
        }
        return res;
    }

    private static void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("u", null, AuthorityUtils.NO_AUTHORITIES));
    }

    @Test
    void nonBlockedRequestsPassWithoutAnyStatusLookup() throws Exception {
        authenticate();
        for (String[] r : List.of(new String[] {"POST", "/api/v1/auth/login"}, new String[] {"GET", "/api/v1/admin/service-mode"},
                new String[] {"PUT", "/api/v1/admin/service-mode"}, new String[] {"GET", "/api/v1/notices"},
                new String[] {"GET", "/api/v1/auth/signup"})) {
            assertThat(run(r[0], r[1]).getStatus()).as(r[1]).isEqualTo(299);
        }
        assertThat(lookups).hasValue(0);
    }

    @Test
    void anonymousMeRequestIsNotJudgedSoAuthorizationGives401() throws Exception {
        assertThat(run("GET", "/api/v1/me/transactions").getStatus()).isEqualTo(299);
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("k", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertThat(run("GET", "/api/v1/me/transactions").getStatus()).isEqualTo(299);
        assertThat(lookups).hasValue(0);
    }

    @Test
    void onGives503WithRetryAfterAndCommonBody() throws Exception {
        authenticate();
        MockHttpServletResponse res = run("GET", "/api/v1/me/transactions");
        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isEqualTo("90");
        JsonNode body = JSON.readTree(res.getContentAsString());
        assertThat(body.get("code").asString()).isEqualTo("SERVICE_MAINTENANCE");
        assertThat(body.has("traceId")).isTrue();
        SecurityContextHolder.clearContext();
        MockHttpServletResponse signup = run("POST", "/api/v1/auth/signup");   // 익명 회원가입도 503
        assertThat(signup.getStatus()).isEqualTo(503);
        assertThat(lookups).hasValue(1);                                     // TTL 안에서는 한 번만 조회
    }

    @Test
    void onWithoutFutureEndOmitsRetryAfter() throws Exception {
        row = Optional.of(new ServiceModeRow(true, null, NOW.minusSeconds(1), 1L, NOW, 1));
        authenticate();
        MockHttpServletResponse res = run("GET", "/api/v1/me/transactions");
        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isNull();
    }

    @Test
    void unknownGives503StatusUnavailableWithRetryAfter30AndOffPasses() throws Exception {
        row = Optional.empty();
        authenticate();
        MockHttpServletResponse res = run("GET", "/api/v1/me/transactions");
        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isEqualTo("30");
        assertThat(JSON.readTree(res.getContentAsString()).get("code").asString()).isEqualTo("SERVICE_STATUS_UNAVAILABLE");
        row = Optional.of(new ServiceModeRow(false, null, null, 1L, NOW, 2));
        assertThat(run("GET", "/api/v1/me/transactions").getStatus()).isEqualTo(299);
    }
}
