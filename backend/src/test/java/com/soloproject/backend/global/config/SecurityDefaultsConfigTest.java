package com.soloproject.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * 보안 기본값 (2026-12-04 P6-7d 개선 F2·F3). 실제 application*.yml을 읽는다(DB 접속·웹 서버 없음).
 * <p>
 * bootRun에만 들어가는 DevTools는 개발 기본값을 이름 {@code devtools}인 속성 원본으로 <b>가장 낮은 우선순위</b>(addLast)에 더한다
 * ({@code DevToolsPropertyDefaultsPostProcessor}, spring-boot-devtools 4.1.2 바이트코드로 확인). 테스트 클래스패스에는 DevTools가 없으므로
 * 같은 값을 같은 위치에 직접 넣어 저장소 설정이 그 기본값보다 우선하는지 확인한다. 실제 bootRun 동작 자체를 검증하는 것은 아니다.
 */
class SecurityDefaultsConfigTest {

    /** DevTools가 4.1.2에서 더하는 기본값 중 이번 개선과 관련된 것 (각 starter jar의 META-INF/spring-devtools.properties) */
    private static final Map<String, Object> DEVTOOLS_DEFAULTS = Map.of(
            "spring.mvc.log-resolved-exception", "true",
            "spring.web.error.include-stacktrace", "always",
            "spring.web.error.include-message", "always",
            "spring.web.error.include-binding-errors", "always",
            "spring.h2.console.enabled", "true");

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    /** 실제 설정 파일로 환경을 만들고, DevTools처럼 가장 낮은 우선순위에 개발 기본값을 더한다 */
    private static ConfigurableEnvironment resolveWithDevtoolsDefaults(String... args) {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return new HashMap<>();   // OS 환경 변수의 영향을 받지 않게 비운다
            }
        };
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class)
                .web(WebApplicationType.NONE).environment(env).logStartupInfo(false).run(args);
        try {
            ConfigurableEnvironment resolved = ctx.getEnvironment();
            resolved.getPropertySources().addLast(new MapPropertySource("devtools", DEVTOOLS_DEFAULTS));
            return resolved;
        } finally {
            ctx.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "local", "test", "h2"})
    void repositoryDefaultsWinOverDevtoolsDefaultsInEveryProfile(String profile) {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=" + profile);
        assertThat(e.getPropertySources().stream().reduce((a, b) -> b).orElseThrow().getName()).isEqualTo("devtools");

        // F2: 처리된 예외 WARN 로그(입력 검증 거부값 평문 기록의 원인)를 남기지 않는다
        assertThat(e.getProperty("spring.mvc.log-resolved-exception", Boolean.class)).as(profile).isFalse();
        // F2: 기본 오류 응답(/error)에 내부 정보를 넣지 않는다
        assertThat(e.getProperty("spring.web.error.include-stacktrace")).as(profile).isEqualTo("never");
        assertThat(e.getProperty("spring.web.error.include-message")).as(profile).isEqualTo("never");
        assertThat(e.getProperty("spring.web.error.include-binding-errors")).as(profile).isEqualTo("never");
        assertThat(e.getProperty("spring.web.error.include-exception", Boolean.class)).as(profile).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "local", "test"})
    void h2ConsoleIsOffAndNotOpenOutsideTheH2Profile(String profile) {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=" + profile);
        assertThat(e.getProperty("spring.h2.console.enabled", Boolean.class)).as(profile).isFalse();
        assertThat(SecurityConfig.h2ConsoleOpen(e)).as(profile).isFalse();
    }

    @Test
    void consoleSettingAloneDoesNotOpenTheConsoleInOtherProfiles() {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=local", "--spring.h2.console.enabled=true");
        assertThat(e.getProperty("spring.h2.console.enabled", Boolean.class)).isTrue();
        assertThat(SecurityConfig.h2ConsoleOpen(e)).isFalse();   // 프로필이 h2가 아니면 경로는 인증 필요
    }

    @Test
    void h2ProfileOpensTheConsoleOnlyOnLocalhost() {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=h2");
        assertThat(e.getProperty("spring.h2.console.enabled", Boolean.class)).isTrue();
        assertThat(e.getProperty("spring.h2.console.path")).isEqualTo("/h2-console");
        assertThat(e.getProperty("server.address")).isEqualTo("127.0.0.1");
        assertThat(SecurityConfig.h2ConsoleOpen(e)).isTrue();
    }

    @Test
    void h2ProfileWithConsoleTurnedOffKeepsThePathClosed() {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=h2", "--spring.h2.console.enabled=false");
        assertThat(SecurityConfig.h2ConsoleOpen(e)).isFalse();
    }

    @Test
    void otherProfilesDoNotBindToLocalhostByThisChange() {
        ConfigurableEnvironment e = resolveWithDevtoolsDefaults("--spring.profiles.active=local");
        assertThat(e.getProperty("server.address")).isNull();   // local·운영 바인딩 정책은 바꾸지 않는다
    }
}
