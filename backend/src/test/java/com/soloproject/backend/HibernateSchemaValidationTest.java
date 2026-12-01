package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;

import jakarta.persistence.EntityManagerFactory;

/**
 * Hibernate 스키마 검증 (P5 5-8 보완 확인). Flyway validate(마이그레이션 체크섬)와 별개로, JPA 엔티티 매핑(User·FinancialProfile·
 * LedgerTransaction)이 V1~V5를 적용한 테스트 전용 DB 스키마와 맞는지 Hibernate가 실제로 검증하는지 확인한다.
 * <ul>
 *   <li>test 프로필의 {@code ddl-auto: validate}가 실제 EntityManagerFactory 설정으로 들어갔는지 (컨텍스트 시작 때 검증이 실행된다)</li>
 *   <li>같은 검증을 지금 스키마에 대해 명시적으로 다시 실행해 통과하는지</li>
 * </ul>
 */
class HibernateSchemaValidationTest extends PostgresIntegrationTest {

    @Autowired
    private EntityManagerFactory emf;

    @Test
    void theApplicationContextValidatesEntityMappingsAgainstTheMigratedSchema() throws Exception {
        assertThat(emf.getProperties().get("hibernate.hbm2ddl.auto")).isEqualTo("validate");
        assertThat(jdbcTemplate.queryForObject("SELECT max(version::int) FROM flyway_schema_history WHERE success",
                Integer.class)).isGreaterThanOrEqualTo(5);                              // V1~V5 적용 뒤의 스키마
        emf.getSchemaManager().validate();                                               // 맞지 않으면 SchemaValidationException
    }
}
