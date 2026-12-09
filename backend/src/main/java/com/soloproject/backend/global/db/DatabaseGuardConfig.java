package com.soloproject.backend.global.db;

import org.flywaydb.core.api.callback.Callback;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * DB 연결 대상·마이그레이션 승인·Hibernate 스키마 자동 변경 보호 빈 (2026-12-08 승인, AGENTS §9.4).
 * <ul>
 *   <li>{@link FlywayTargetGuardStrategy}: Spring 자동 migrate의 주 보호(접속 대상 + 미승인 마이그레이션 차단)</li>
 *   <li>{@link FlywayTargetAfterConnectCallback}: Flyway 실제 연결 재확인(모든 Flyway 명령)</li>
 *   <li>{@link HibernateSchemaActionGuard}: ddl-auto 등 none·validate 외 거부(h2 URL 제외)</li>
 * </ul>
 * 설정 값은 사용할 때마다 Environment에서 읽는다. 빈 생성 자체는 DB에 접속하지 않는다.
 */
@Configuration(proxyBeanMethods = false)
public class DatabaseGuardConfig {

    @Bean
    public FlywayMigrationStrategy flywayTargetGuardStrategy(Environment env) {
        return new FlywayTargetGuardStrategy(
                () -> env.getProperty(DatabaseGuardMode.MODE_PROPERTY),
                () -> env.getProperty(DatabaseTargetPolicy.APPROVAL_PROPERTY));
    }

    @Bean
    public Callback flywayTargetAfterConnectCallback(Environment env) {
        return new FlywayTargetAfterConnectCallback(() -> env.getProperty(DatabaseGuardMode.MODE_PROPERTY));
    }

    @Bean
    public HibernatePropertiesCustomizer hibernateSchemaActionGuard(Environment env) {
        return new HibernateSchemaActionGuard(() -> env.getProperty("spring.datasource.url"));
    }
}
