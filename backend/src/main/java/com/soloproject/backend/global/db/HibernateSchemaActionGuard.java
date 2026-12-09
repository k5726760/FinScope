package com.soloproject.backend.global.db;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.core.Ordered;

/**
 * Hibernate 스키마 자동 변경 차단 (2026-12-08 승인). Flyway 보호와 별개의 경로다(Flyway가 꺼져 있어도 적용).
 * Spring Boot가 {@code spring.jpa.hibernate.ddl-auto}를 최종 값으로 정한 뒤(기본값 계산 포함) 이 고객화가 마지막 순서로 실행된다.
 * 다음 키의 값이 none·validate가 아니면 EntityManagerFactory를 만들기 전에 기동을 중단한다:
 * {@code hibernate.hbm2ddl.auto}, {@code jakarta.persistence.schema-generation.database.action},
 * {@code javax.persistence.schema-generation.database.action}.
 * <p>적용 범위: DataSource URL이 {@code jdbc:h2:}인 경우만 제외한다(h2 데모 프로필의 create-drop 유지).
 * 그 밖(PostgreSQL, URL을 알 수 없음)은 모드 설정과 관계없이 적용한다.
 * <p>한계: 이 검사는 JPA 설정만 본다. {@code spring.sql.init}, MyBatis 스크립트, 수동 SQL 등 다른 스키마 변경 경로는 막지 않는다.
 */
public final class HibernateSchemaActionGuard implements HibernatePropertiesCustomizer, Ordered {

    static final Set<String> SCHEMA_ACTION_KEYS = Set.of(
            "hibernate.hbm2ddl.auto",
            "jakarta.persistence.schema-generation.database.action",
            "javax.persistence.schema-generation.database.action");
    static final Set<String> ALLOWED_ACTIONS = Set.of("none", "validate");

    private final Supplier<String> datasourceUrl;

    public HibernateSchemaActionGuard(Supplier<String> datasourceUrl) {
        this.datasourceUrl = datasourceUrl;
    }

    @Override
    public void customize(Map<String, Object> hibernateProperties) {
        String url = datasourceUrl.get();
        if (url != null && url.startsWith("jdbc:h2:")) {
            return;
        }
        for (String key : SCHEMA_ACTION_KEYS) {
            Object value = hibernateProperties.get(key);
            if (value == null) {
                continue;
            }
            String action = value.toString().strip().toLowerCase(Locale.ROOT);
            if (!action.isEmpty() && !ALLOWED_ACTIONS.contains(action)) {
                throw new DatabaseGuardException("Hibernate 스키마 자동 변경(" + key + "=" + action
                        + ")은 허용하지 않습니다. 스키마는 Flyway로만 바꿉니다(validate 또는 none).");
            }
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
