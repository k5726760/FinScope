package com.soloproject.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * 애플리케이션 컨텍스트가 테스트 전용 DB로 뜨는지 확인한다.
 * (이전에는 application.yml의 localhost 개발 DB로 접속했다 → AGENTS §9.4 위반이라 기반 클래스로 바꿈)
 */
class BackendApplicationTests extends PostgresIntegrationTest {

    @Autowired
    private Clock clock;

    @Test
    void contextLoads() {
    }

    @Test
    void connectsOnlyToTestDatabaseWithNonSuperuser() {
        String database = jdbcTemplate.queryForObject("SELECT current_database()", String.class);
        String user = jdbcTemplate.queryForObject("SELECT current_user", String.class);
        Boolean superuser = jdbcTemplate.queryForObject(
                "SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class);

        assertThat(database).endsWith("_test");
        assertThat(user).endsWith("_test");
        assertThat(superuser).isFalse();
        assertThat(jdbcTemplate.queryForObject("SHOW server_version", String.class)).startsWith("16");
    }

    @Test
    void clockUsesAsiaSeoul() {
        assertThat(clock.getZone()).isEqualTo(ZoneId.of("Asia/Seoul"));
    }
}
