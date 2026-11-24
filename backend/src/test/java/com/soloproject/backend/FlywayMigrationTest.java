package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 모든 마이그레이션을 테스트 전용 DB에 처음부터 적용하고 {@code Flyway.validate()}를 실행한다 (AGENTS §9.4).
 * Gradle Flyway 플러그인(flywayValidate)은 쓰지 않는다. 마이그레이션 파일(V1__init.sql 등)은 P1에서 추가한다.
 */
class FlywayMigrationTest extends PostgresIntegrationTest {

    @Autowired
    private Flyway flyway;

    @Test
    void appliesAllMigrationsFromScratchAndValidates() throws Exception {
        // Flyway가 실제로 쓰는 연결도 테스트 전용 DB인지 확인한 뒤에만 clean 한다
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            TestDatabaseGuard.verifyConnection(connection);
        }

        flyway.clean();
        flyway.migrate();
        flyway.validate();

        assertThat(flyway.info().pending()).isEmpty();
    }
}
