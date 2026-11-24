package com.soloproject.backend.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

/** 단위 테스트: DB 없이 테스트 DB 가드의 판정만 확인한다 (AGENTS §9.4). */
class TestDatabaseGuardTest {

    private static final String TEST_URL = "jdbc:postgresql://localhost:5432/soloproject_test";

    @Test
    void acceptsTestDatabaseAndTestAccount() {
        assertThatCode(() -> TestDatabaseGuard.assertSafeConfig(TEST_URL, "soloproject_test"))
                .doesNotThrowAnyException();
        assertThatCode(() -> TestDatabaseGuard.assertSafeConfig(TEST_URL + "?sslmode=disable", "app_test"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsDevelopmentDatabase() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeConfig(
                "jdbc:postgresql://localhost:5432/soloproject", "soloproject_test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB 이름");
    }

    @Test
    void rejectsDevelopmentOrSuperuserAccount() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeConfig(TEST_URL, "postgres"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeConfig(TEST_URL, "soloproject"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsNonPostgresUrl() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeConfig("jdbc:h2:mem:soloproject_test", "sa_test"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsUnsafeSession() {
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeSession("soloproject", "soloproject_test", false))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeSession("soloproject_test", "postgres", true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TestDatabaseGuard.assertSafeSession("soloproject_test", "admin_test", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("슈퍼유저");
        assertThatCode(() -> TestDatabaseGuard.assertSafeSession("soloproject_test", "soloproject_test", false))
                .doesNotThrowAnyException();
    }

    @Test
    void failsWhenSettingsMissingAndNeverPrintsPassword() {
        assertThatThrownBy(() -> TestDatabaseGuard.settingsFrom(Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TEST_DB_URL");

        var settings = TestDatabaseGuard.settingsFrom(Map.of(
                "TEST_DB_URL", TEST_URL, "TEST_DB_USERNAME", "soloproject_test", "TEST_DB_PASSWORD", "s3cr3t-value"));
        assertThat(settings.toString()).doesNotContain("s3cr3t-value");
    }
}
