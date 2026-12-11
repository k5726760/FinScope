package com.soloproject.backend.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 요청 ID 출처 표시 (2026-12-11 PX X7 보안 보완). 기존 헤더 채택 규칙·응답 헤더·traceId(MDC)는 그대로이고,
 * 서버가 직접 만든 ID만 {@link RequestIdFilter#serverGeneratedRequestId}로 나온다. 클라이언트 값은 UUID 형식이어도 서버 생성으로 보지 않는다.
 * 합성 값만 쓴다(실제 토큰·비밀번호 아님).
 */
class RequestIdFilterUnitTest {

    private static final String UUID_PATTERN = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";

    /** 계정 토큰 원문과 같은 모양(32바이트 Base64URL 43자)의 합성 값 */
    static String syntheticTokenShaped() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 7 + 3);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record Run(MockHttpServletRequest request, MockHttpServletResponse response, String mdcInChain) {
    }

    private static Run filter(String header) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/me");
        if (header != null) {
            request.addHeader(RequestIdFilter.HEADER, header);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdc = new AtomicReference<>();
        new RequestIdFilter().doFilter(request, response, (req, res) -> mdc.set(MDC.get(RequestIdFilter.MDC_KEY)));
        return new Run(request, response, mdc.get());
    }

    private static void assertClientValueKeptButNotServerGenerated(String supplied) throws Exception {
        Run run = filter(supplied);
        assertThat(run.response().getHeader(RequestIdFilter.HEADER)).isEqualTo(supplied);          // 기존 계약: 응답 헤더
        assertThat(run.request().getAttribute(RequestIdFilter.ATTRIBUTE)).isEqualTo(supplied);     // 기존 계약: traceId 원천
        assertThat(RequestIdFilter.currentRequestId(run.request())).isEqualTo(supplied);
        assertThat(run.mdcInChain()).isEqualTo(supplied);                                           // 기존 계약: 로그 traceId
        assertThat(run.request().getAttribute(RequestIdFilter.GENERATED_ATTRIBUTE)).isNull();
        assertThat(RequestIdFilter.serverGeneratedRequestId(run.request())).isEmpty();
    }

    @Test
    void tokenShapedClientValueKeepsHttpContractButIsNotServerGenerated() throws Exception {
        String supplied = syntheticTokenShaped();
        assertThat(supplied).hasSize(43);
        assertClientValueKeptButNotServerGenerated(supplied);
    }

    @Test
    void credentialShapedClientValueIsNotServerGenerated() throws Exception {
        assertClientValueKeptButNotServerGenerated("Synthetic.Cred-2026:x7");
    }

    @Test
    void clientSuppliedUuidIsNotMistakenForServerGenerated() throws Exception {
        String supplied = "3f2b8c1e-9a4d-4e7f-8b21-6c5d4e3f2a10";
        assertThat(supplied).matches(UUID_PATTERN);
        assertClientValueKeptButNotServerGenerated(supplied);
    }

    @Test
    void missingHeaderIsGeneratedAndMarked() throws Exception {
        Run run = filter(null);
        String id = run.response().getHeader(RequestIdFilter.HEADER);
        assertThat(id).matches(UUID_PATTERN);
        assertThat(run.request().getAttribute(RequestIdFilter.ATTRIBUTE)).isEqualTo(id);
        assertThat(run.mdcInChain()).isEqualTo(id);
        assertThat(RequestIdFilter.serverGeneratedRequestId(run.request())).contains(id);
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();                                      // 기존: 요청 뒤 MDC 정리
    }

    @Test
    void invalidHeaderIsReplacedByGeneratedValueAndOnlyThatIsMarked() throws Exception {
        for (String invalid : new String[] {"", "bad id with spaces", "abc\r\nFAKE-LOG", "x".repeat(101), "user@example.com"}) {
            Run run = filter(invalid);
            String id = run.response().getHeader(RequestIdFilter.HEADER);
            assertThat(id).as(invalid).matches(UUID_PATTERN).isNotEqualTo(invalid);
            assertThat(RequestIdFilter.serverGeneratedRequestId(run.request())).as(invalid).contains(id);
        }
    }

    @Test
    void unknownOriginIsNeverServerGenerated() {
        assertThat(RequestIdFilter.serverGeneratedRequestId(null)).isEmpty();

        MockHttpServletRequest noFilter = new MockHttpServletRequest();
        noFilter.setAttribute(RequestIdFilter.ATTRIBUTE, "3f2b8c1e-9a4d-4e7f-8b21-6c5d4e3f2a10");   // 표시 없음
        assertThat(RequestIdFilter.serverGeneratedRequestId(noFilter)).isEmpty();

        MockHttpServletRequest mismatch = new MockHttpServletRequest();
        mismatch.setAttribute(RequestIdFilter.ATTRIBUTE, "client-value");
        mismatch.setAttribute(RequestIdFilter.GENERATED_ATTRIBUTE, "other-generated-value");        // 표시와 현재 ID 불일치
        assertThat(RequestIdFilter.serverGeneratedRequestId(mismatch)).isEmpty();

        MockHttpServletRequest wrongType = new MockHttpServletRequest();
        wrongType.setAttribute(RequestIdFilter.ATTRIBUTE, "client-value");
        wrongType.setAttribute(RequestIdFilter.GENERATED_ATTRIBUTE, Boolean.TRUE);                  // 값이 아닌 표시
        assertThat(RequestIdFilter.serverGeneratedRequestId(wrongType)).isEmpty();

        assertThat(RequestIdFilter.serverGeneratedRequestId(new MockHttpServletRequest())).isEmpty();  // ID 없음
    }

    @Test
    void headerNamedLikeTheInternalMarkerHasNoEffect() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/me");
        request.addHeader(RequestIdFilter.HEADER, "client-value");
        request.addHeader(RequestIdFilter.GENERATED_ATTRIBUTE, "client-value");
        new RequestIdFilter().doFilter(request, new MockHttpServletResponse(), (req, res) -> { });
        assertThat(RequestIdFilter.serverGeneratedRequestId(request)).isEmpty();
    }

    @Test
    void fallbackGenerationWithoutFilterIsMarkedAndStable() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        String id = RequestIdFilter.currentRequestId(request);
        assertThat(id).matches(UUID_PATTERN);
        assertThat(RequestIdFilter.currentRequestId(request)).isEqualTo(id);
        assertThat(RequestIdFilter.serverGeneratedRequestId(request)).contains(id);
    }
}
