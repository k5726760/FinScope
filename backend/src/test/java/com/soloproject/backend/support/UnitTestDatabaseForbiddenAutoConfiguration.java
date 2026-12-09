package com.soloproject.backend.support;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * 테스트 클래스패스 전용 자동 구성 (2026-12-08, AGENTS §9.4). 시스템 속성 {@code soloproject.test.db=forbidden}(Gradle
 * {@code unitTest})일 때만 등록된다. 그 실행에서 어떤 Spring Boot 컨텍스트가 DataSource 빈을 만들려 하면 <b>초기화(연결 풀 시작) 전에</b>
 * 실패시킨다. PostgresIntegrationTest를 거치지 않는 {@code @SpringBootTest}가 application.yml의 기본 DB 주소로 접속하는 경로를 막는다.
 * 속성이 없으면(test·integrationTest·build) 등록되지 않아 아무 동작도 바꾸지 않는다.
 */
@AutoConfiguration
@ConditionalOnProperty(name = TestDatabaseGuard.DB_ACCESS_PROPERTY, havingValue = TestDatabaseGuard.DB_ACCESS_FORBIDDEN)
public class UnitTestDatabaseForbiddenAutoConfiguration {

    @Bean
    static BeanPostProcessor unitTestDataSourceForbidden() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof DataSource) {   // 이 빈은 속성이 forbidden일 때만 있다 → 항상 거부
                    throw new IllegalStateException("DB를 쓰지 않는 테스트 실행(" + TestDatabaseGuard.DB_ACCESS_PROPERTY + "="
                            + TestDatabaseGuard.DB_ACCESS_FORBIDDEN + ", Gradle unitTest)에서 DataSource 빈 '" + beanName
                            + "'을(를) 만들려고 했습니다. 연결 전에 중단합니다.");
                }
                return bean;
            }
        };
    }
}
