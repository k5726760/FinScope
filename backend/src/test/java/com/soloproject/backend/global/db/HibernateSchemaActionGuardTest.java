package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Hibernate 스키마 자동 변경 차단 (DB 없음, 2026-12-08). */
class HibernateSchemaActionGuardTest {

    private static final String PG = "jdbc:postgresql://localhost:5432/soloproject_manual";

    private static Map<String, Object> props(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    @ParameterizedTest
    @ValueSource(strings = {"validate", "none", "VALIDATE", " none "})
    void validateAndNoneAllowed(String action) {
        assertThatCode(() -> new HibernateSchemaActionGuard(() -> PG).customize(props("hibernate.hbm2ddl.auto", action)))
                .doesNotThrowAnyException();
    }

    @Test
    void absentActionAllowed() {
        // ddl-auto=none이면 Spring Boot가 키를 지운다
        assertThatCode(() -> new HibernateSchemaActionGuard(() -> PG).customize(new HashMap<>())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"update", "create", "create-drop", "create-only", "drop", "truncate"})
    void schemaChangingActionsRejectedOnPostgres(String action) {
        for (String key : HibernateSchemaActionGuard.SCHEMA_ACTION_KEYS) {
            assertThatThrownBy(() -> new HibernateSchemaActionGuard(() -> PG).customize(props(key, action)))
                    .as(key).isInstanceOf(DatabaseGuardException.class).hasMessageContaining(key);
        }
    }

    @Test
    void unknownUrlIsTreatedAsProtected() {
        assertThatThrownBy(() -> new HibernateSchemaActionGuard(() -> null).customize(props("hibernate.hbm2ddl.auto", "update")))
                .isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void h2DemoProfileKeepsCreateDrop() {
        // application-h2.yml: jdbc:h2:mem:..., ddl-auto create-drop (기존 데모 동작 유지)
        assertThatCode(() -> new HibernateSchemaActionGuard(() -> "jdbc:h2:mem:soloproject;MODE=PostgreSQL")
                .customize(props("hibernate.hbm2ddl.auto", "create-drop"))).doesNotThrowAnyException();
    }
}
