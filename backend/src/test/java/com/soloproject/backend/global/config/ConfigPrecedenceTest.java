package com.soloproject.backend.global.config;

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
 * DB·환경 변수 설정 우선순위 (실제 application.yml 사용, DB 접속 없음).
 * 자동 설정을 켜지 않은 빈 컨텍스트로 값이 어떻게 결정되는지만 본다. OS 환경 변수는 가짜 맵으로 바꿔 넣는다.
 */
class ConfigPrecedenceTest {

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }

    private static Environment resolve(Map<String, Object> osEnv, String... args) {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return osEnv;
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

    private static String url(Environment e) { return e.getProperty("spring.datasource.url"); }
    private static String user(Environment e) { return e.getProperty("spring.datasource.username"); }
    private static String pw(Environment e) { return e.getProperty("spring.datasource.password"); }

    @Test
    void withoutEnvironmentUsesDevDefaultsAndNoPassword() {
        Environment e = resolve(new HashMap<>());
        assertThat(url(e)).isEqualTo("jdbc:postgresql://localhost:5432/soloproject");
        assertThat(user(e)).isEqualTo("soloproject_app");
        assertThat(pw(e)).isEmpty();
    }

    @Test
    void dbVariablesFillPlaceholders() {
        Environment e = resolve(new HashMap<>(Map.of("DB_URL", "jdbc:postgresql://h/db1", "DB_USERNAME", "u1",
                "DB_PASSWORD", "p1")));
        assertThat(url(e)).isEqualTo("jdbc:postgresql://h/db1");
        assertThat(user(e)).isEqualTo("u1");
        assertThat(pw(e)).isEqualTo("p1");
    }

    @Test
    void springDatasourceVariablesBeatDbVariables() {
        Environment e = resolve(new HashMap<>(Map.of("DB_URL", "jdbc:postgresql://h/db1",
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://h/db2", "SPRING_DATASOURCE_PASSWORD", "p2",
                "DB_PASSWORD", "p1")));
        assertThat(url(e)).isEqualTo("jdbc:postgresql://h/db2");
        assertThat(pw(e)).isEqualTo("p2");
    }

    @Test
    void commandLineBeatsEnvironment() {
        Environment e = resolve(new HashMap<>(Map.of("SPRING_DATASOURCE_URL", "jdbc:postgresql://h/db2")),
                "--spring.datasource.url=jdbc:postgresql://h/cli");
        assertThat(url(e)).isEqualTo("jdbc:postgresql://h/cli");
    }

    /**
     * application-secret.yml과 같은 방식으로 import된 파일의 spring.datasource.password는
     * application.yml의 ${DB_PASSWORD}보다 우선한다 → DB_PASSWORD만 설정하면 secret 파일 값이 쓰인다.
     * SPRING_DATASOURCE_PASSWORD 환경 변수는 import 파일보다 우선한다.
     */
    @Test
    void importedSecretFileBeatsDbPasswordButNotSpringDatasourcePassword() {
        String imp = "--spring.config.import=optional:classpath:precedence/secret-like.yml";
        assertThat(pw(resolve(new HashMap<>(Map.of("DB_PASSWORD", "p1")), imp))).isEqualTo("from-secret-like-file");
        assertThat(pw(resolve(new HashMap<>(Map.of("DB_PASSWORD", "p1", "SPRING_DATASOURCE_PASSWORD", "p2")), imp)))
                .isEqualTo("p2");
    }

    @Test
    void realSecretFileIsNotOnTheBuildClasspath() {
        assertThat(getClass().getClassLoader().getResource("application-secret.yml")).isNull();
        assertThat(getClass().getClassLoader().getResource("application.yml")).isNotNull();
    }
}
