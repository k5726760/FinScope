package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.support.HttpApiTest;

/**
 * H2 콘솔 접근 제한 (2026-12-04 P6-7d 개선 F3) — 실제 HTTP + 테스트 전용 DB.
 * 이전에는 SecurityConfig가 프로필과 관계없이 {@code /h2-console/**}를 인증 없이 열었다. 이제 h2 프로필이면서 콘솔 설정이 true일 때만 연다.
 * 그 밖에서는 일반 API와 같이 인증이 필요하므로 토큰 없는 요청은 공통 형식의 401이다(경로가 실제로 있든 없든 보안 필터가 먼저 막는다).
 */
class H2ConsoleAccessIntegrationTest extends HttpApiTest {

    @Test
    void anonymousH2ConsoleRequestsAreRejectedInTheTestProfile() {
        for (String path : new String[] {"/h2-console", "/h2-console/", "/h2-console/login.do"}) {
            Res res = get(path);
            assertThat(res.status()).as(path).isEqualTo(401);
            assertThat(res.json().get("code").asString()).as(path).isEqualTo("UNAUTHORIZED");
        }
    }

    @Test
    void publicEndpointsStayOpen() {
        assertThat(get("/api/health").status()).isEqualTo(200);
        assertThat(get("/api/v1/categories").status()).isEqualTo(200);
        assertThat(get("/api/v1/me").status()).isEqualTo(401);
    }
}
