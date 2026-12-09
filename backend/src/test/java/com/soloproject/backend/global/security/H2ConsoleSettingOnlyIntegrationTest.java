package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.soloproject.backend.support.HttpApiTest;

/**
 * H2 콘솔 설정만 true이고 h2 프로필이 아닌 경우 (2026-12-04 P6-7d 개선 F3) — 실제 HTTP + 테스트 전용 DB.
 * 콘솔 서블릿은 등록되지만 SecurityConfig가 경로를 열지 않으므로 인증 없는 요청은 공통 형식의 401이다.
 */
@TestPropertySource(properties = "spring.h2.console.enabled=true")
class H2ConsoleSettingOnlyIntegrationTest extends HttpApiTest {

    @Test
    void consoleIsStillBehindAuthenticationWithoutTheH2Profile() {
        for (String path : new String[] {"/h2-console", "/h2-console/login.do"}) {
            Res res = get(path);
            assertThat(res.status()).as(path).isEqualTo(401);
            assertThat(res.json().get("code").asString()).as(path).isEqualTo("UNAUTHORIZED");
        }
    }
}
