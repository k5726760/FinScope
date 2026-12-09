package com.soloproject.backend.support;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * DB 금지 실행에서 Spring Boot 컨텍스트의 DataSource 생성을 연결 전에 막는지 (2026-12-08). 실제 DB에 접속하지 않는다:
 * 주소는 닫힌 포트(127.0.0.1:9)이고 Hikari는 빈 생성만으로 연결하지 않는다.
 */
class UnitTestDatabaseForbiddenAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                    UnitTestDatabaseForbiddenAutoConfiguration.class))
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:9/never_test",
                    "spring.datasource.username=never_test", "spring.datasource.password=unused");

    @Test
    void forbiddenRunFailsWhenADataSourceBeanIsCreated() {
        runner.withPropertyValues(TestDatabaseGuard.DB_ACCESS_PROPERTY + "=" + TestDatabaseGuard.DB_ACCESS_FORBIDDEN)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("DataSource")
                            .hasMessageContaining("soloproject.test.db=forbidden");
                });
    }

    /** 속성이 forbidden이 아니면(test·integrationTest) 등록되지 않고 DataSource 빈이 그대로 만들어진다(연결 없음) */
    @Test
    void otherwiseItDoesNothing() {
        runner.withPropertyValues(TestDatabaseGuard.DB_ACCESS_PROPERTY + "=allowed").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(DataSource.class);
            assertThat(ctx).doesNotHaveBean("unitTestDataSourceForbidden");
        });
    }
}
