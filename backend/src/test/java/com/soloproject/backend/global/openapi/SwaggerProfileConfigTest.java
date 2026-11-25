package com.soloproject.backend.global.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

/**
 * 프로필별 Swagger 설정 값 (실제 application.yml·application-local.yml 사용, DB 접속·웹 서버 없음).
 * 기본: 꺼짐. local 프로필: 켜짐. 두 경우 모두 JWT를 브라우저에 저장하지 않는다.
 */
class SwaggerProfileConfigTest {

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    private static Environment resolve(String... args) {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return new HashMap<>();   // OS 환경 변수의 영향을 받지 않게 비운다
            }
        };
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Empty.class)
                .web(WebApplicationType.NONE).environment(env).logStartupInfo(false).run(args);
        try {
            return ctx.getEnvironment();
        } finally {
            ctx.close();
        }
    }

    @Test
    void docsAreDisabledWithoutLocalProfile() {
        Environment e = resolve("--spring.profiles.active=default");
        assertThat(e.getProperty("springdoc.api-docs.enabled", Boolean.class)).isFalse();
        assertThat(e.getProperty("springdoc.swagger-ui.enabled", Boolean.class)).isFalse();
        assertThat(e.getProperty("springdoc.swagger-ui.persist-authorization", Boolean.class)).isFalse();
    }

    @Test
    void docsAreEnabledOnlyInLocalProfileAndTokenIsNotPersisted() {
        Environment e = resolve("--spring.profiles.active=local");
        assertThat(e.getProperty("springdoc.api-docs.enabled", Boolean.class)).isTrue();
        assertThat(e.getProperty("springdoc.swagger-ui.enabled", Boolean.class)).isTrue();
        assertThat(e.getProperty("springdoc.swagger-ui.persist-authorization", Boolean.class)).isFalse();
    }

    @Test
    void testProfileKeepsDocsDisabled() {
        Environment e = resolve("--spring.profiles.active=test");
        assertThat(e.getProperty("springdoc.api-docs.enabled", Boolean.class)).isFalse();
    }
}
