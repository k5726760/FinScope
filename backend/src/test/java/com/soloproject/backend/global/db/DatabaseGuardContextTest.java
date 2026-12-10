package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayDataSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;

/**
 * Spring Boot Flyway 자동 구성 + 보호 빈을 실제로 조립해 확인한다 (ApplicationContextRunner, 가짜 JDBC, DB 없음).
 * <ul>
 *   <li>Flyway 전용 DataSource({@code @FlywayDataSource})가 있으면 그것을 검사하고 앱 기본 DataSource는 건드리지 않는다.</li>
 *   <li>모드 누락·대상 불일치·미승인 대기 마이그레이션이면 컨텍스트 시작이 실패하고 DDL·쓰기 SQL이 나가지 않는다.</li>
 * </ul>
 */
class DatabaseGuardContextTest {

    static FakeJdbc appJdbc;
    static FakeJdbc flywayJdbc;

    @Configuration(proxyBeanMethods = false)
    static class DataSources {
        @Bean
        @Primary
        DataSource appDataSource() {
            return appJdbc.dataSource();
        }

        @Bean
        @FlywayDataSource
        DataSource migrationDataSource() {
            return flywayJdbc.dataSource();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
            .withUserConfiguration(DataSources.class, DatabaseGuardConfig.class);

    private static boolean hasGuardCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof DatabaseGuardException) {
                return true;
            }
        }
        return false;
    }

    @Test
    void missingModeFailsStartupBeforeAnyConnection() {
        appJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject", "soloproject_app"));
        flywayJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));

        runner.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(hasGuardCause(ctx.getStartupFailure())).as("%s", ctx.getStartupFailure()).isTrue();
        });
        assertThat(flywayJdbc.connectionsOpened).isZero();
        assertThat(appJdbc.connectionsOpened).isZero();
    }

    @Test
    void wrongFlywayTargetFailsStartupAndOnlyProbeSqlWasSent() {
        appJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        flywayJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject", "soloproject_app"));   // Flyway 쪽만 개발 DB

        runner.withPropertyValues("app.db-guard.mode=MANUAL").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(hasGuardCause(ctx.getStartupFailure())).as("%s", ctx.getStartupFailure()).isTrue();
        });
        assertThat(flywayJdbc.probeCount()).isEqualTo(1);
        assertThat(flywayJdbc.otherSql()).as("검사 전 Flyway SQL 없음").isEmpty();
        assertThat(appJdbc.connectionsOpened).as("앱 기본 DataSource는 검사·사용하지 않음").isZero();
    }

    @Test
    void unapprovedPendingMigrationsFailStartupWithoutDdl() {
        appJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        flywayJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));

        // 이력 테이블이 비어 있는 가짜 DB → V1~V6 대기, 승인값 없음
        runner.withPropertyValues("app.db-guard.mode=MANUAL").run(ctx -> {
            assertThat(ctx).hasFailed();
            Throwable failure = ctx.getStartupFailure();
            assertThat(hasGuardCause(failure)).as("%s", failure).isTrue();
            assertThat(rootGuard(failure).getMessage()).contains("승인되지 않은 대기 마이그레이션");
        });
        assertThat(flywayJdbc.anyDdlOrWrite()).as("보낸 SQL: %s", flywayJdbc.sql).isFalse();
        assertThat(appJdbc.connectionsOpened).isZero();
    }

    @Test
    void approvalForAnotherDatabaseFailsStartup() {
        appJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        flywayJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));

        runner.withPropertyValues("app.db-guard.mode=MANUAL", "app.db-guard.migration-approval=soloproject:6").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(hasGuardCause(ctx.getStartupFailure())).isTrue();
        });
        assertThat(flywayJdbc.anyDdlOrWrite()).isFalse();
    }

    @Test
    void profileFilesSelectExpectedModes() {
        assertThat(yaml("application.yml").getProperty("app.db-guard.mode")).as("기본 설정에는 모드 없음(fail-closed)").isNull();
        assertThat(yaml("application.yml").getProperty("app.db-guard.migration-approval")).isNull();
        assertThat(yaml("application-local.yml").getProperty("app.db-guard.mode")).isEqualTo("DEVELOPMENT");
        assertThat(yaml("application-local.yml").getProperty("app.db-guard.migration-approval")).isNull();
        assertThat(yaml("application-test.yml").getProperty("app.db-guard.mode")).isEqualTo("TEST");
        assertThat(yaml("application-test.yml").getProperty("app.db-guard.migration-approval")).isNull();
        assertThat(yaml("application-h2.yml").getProperty("spring.flyway.enabled")).isEqualTo("false");
        // 2026-12-10 X2 보완: h2 프로필에 메일 설정을 더해도 DB 보호 모드·승인값은 두지 않는다(h2 URL은 기존 예외 그대로)
        assertThat(yaml("application-h2.yml").getProperty("app.db-guard.mode")).isNull();
        assertThat(yaml("application-h2.yml").getProperty("app.db-guard.migration-approval")).isNull();
        assertThat(yaml("application-h2.yml").getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("create-drop");
    }

    private static Properties yaml(String name) {
        YamlPropertiesFactoryBean f = new YamlPropertiesFactoryBean();
        f.setResources(new ClassPathResource(name));
        Properties p = f.getObject();
        assertThat(p).as(name).isNotNull();
        return p;
    }

    private static Throwable rootGuard(Throwable t) {
        Throwable found = null;
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof DatabaseGuardException) {
                found = c;
            }
        }
        return found;
    }
}
