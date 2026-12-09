package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.Test;

/**
 * Strategy가 Flyway 설정의 DataSource를 검사하고, 실패하면 migrate를 부르지 않는지 (모의 Flyway·가짜 JDBC, DB 없음).
 */
class FlywayTargetGuardStrategyTest {

    private static Flyway flywayWith(DataSource ds, MigrationVersion current, String... pendingVersions) {
        Flyway flyway = mock(Flyway.class);
        Configuration config = mock(Configuration.class);
        when(flyway.getConfiguration()).thenReturn(config);
        when(config.getDataSource()).thenReturn(ds);
        MigrationInfoService info = mock(MigrationInfoService.class);
        MigrationInfo currentInfo = null;
        if (current != null) {
            currentInfo = mock(MigrationInfo.class);
            when(currentInfo.getVersion()).thenReturn(current);
        }
        when(info.current()).thenReturn(currentInfo);
        MigrationInfo[] pending = new MigrationInfo[pendingVersions.length];
        for (int i = 0; i < pendingVersions.length; i++) {
            MigrationInfo p = mock(MigrationInfo.class);
            when(p.getVersion()).thenReturn(MigrationVersion.fromVersion(pendingVersions[i]));
            when(p.getDescription()).thenReturn("v" + pendingVersions[i]);
            pending[i] = p;
        }
        when(info.pending()).thenReturn(pending);
        when(flyway.info()).thenReturn(info);
        return flyway;
    }

    private static FlywayTargetGuardStrategy strategy(String mode, String approval) {
        return new FlywayTargetGuardStrategy(() -> mode, () -> approval);
    }

    @Test
    void manualDatabaseUpToDateMigratesNormally() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Flyway flyway = flywayWith(jdbc.dataSource(), MigrationVersion.fromVersion("6"));

        strategy("MANUAL", null).migrate(flyway);

        verify(flyway).migrate();
        assertThat(jdbc.probeCount()).isEqualTo(1);
        assertThat(jdbc.otherSql()).isEmpty();
    }

    @Test
    void manualFirstMigrationWithApprovalMigrates() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Flyway flyway = flywayWith(jdbc.dataSource(), null, "1", "2", "3", "4", "5", "6");

        strategy("MANUAL", "soloproject_manual:6").migrate(flyway);

        verify(flyway).migrate();
    }

    @Test
    void developmentDatabaseInManualModeNeverMigrates() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject", "soloproject_app"));
        Flyway flyway = flywayWith(jdbc.dataSource(), MigrationVersion.fromVersion("6"));

        assertThatThrownBy(() -> strategy("MANUAL", null).migrate(flyway)).isInstanceOf(DatabaseGuardException.class);

        verify(flyway, never()).migrate();
        verify(flyway, never()).info();   // 대상 확인 실패 시 Flyway 명령 자체를 부르지 않음
    }

    @Test
    void testDatabaseInManualModeNeverMigrates() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_test", "soloproject_test"));
        Flyway flyway = flywayWith(jdbc.dataSource(), MigrationVersion.fromVersion("6"));

        assertThatThrownBy(() -> strategy("MANUAL", null).migrate(flyway)).isInstanceOf(DatabaseGuardException.class);
        verify(flyway, never()).migrate();
    }

    @Test
    void unapprovedPendingOnDevelopmentDatabaseNeverMigrates() {
        // 2026-12-08 두 번째 사고 재현: local 프로필(DEVELOPMENT)로 개발 DB에 접속, V3~V6 대기
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject", "soloproject_app"));
        Flyway flyway = flywayWith(jdbc.dataSource(), MigrationVersion.fromVersion("2"), "3", "4", "5", "6");

        assertThatThrownBy(() -> strategy("DEVELOPMENT", null).migrate(flyway))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("승인되지 않은 대기 마이그레이션");
        verify(flyway, never()).migrate();
    }

    @Test
    void approvalFailuresNeverMigrate() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        for (String approval : new String[] {null, "soloproject:6", "soloproject_manual:5", "soloproject_manual:7"}) {
            Flyway flyway = flywayWith(jdbc.dataSource(), null, "1", "2", "3", "4", "5", "6");
            assertThatThrownBy(() -> strategy("MANUAL", approval).migrate(flyway))
                    .as("approval=%s", approval).isInstanceOf(DatabaseGuardException.class);
            verify(flyway, never()).migrate();
        }
    }

    @Test
    void missingOrInvalidModeFailsBeforeConnecting() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        for (String mode : new String[] {null, "", "manual", "PROD"}) {
            Flyway flyway = flywayWith(jdbc.dataSource(), MigrationVersion.fromVersion("6"));
            assertThatThrownBy(() -> strategy(mode, null).migrate(flyway)).isInstanceOf(DatabaseGuardException.class);
            verify(flyway, never()).migrate();
        }
        assertThat(jdbc.connectionsOpened).isZero();
    }

    @Test
    void malformedApprovalFailsBeforeConnecting() {
        FakeJdbc jdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Flyway flyway = flywayWith(jdbc.dataSource(), null, "1");
        assertThatThrownBy(() -> strategy("MANUAL", "soloproject_manual:six").migrate(flyway))
                .isInstanceOf(DatabaseGuardException.class);
        verify(flyway, never()).migrate();
        assertThat(jdbc.connectionsOpened).isZero();
    }

    @Test
    void probeQueryFailureOrMissingDataSourceNeverMigrates() {
        FakeJdbc failing = FakeJdbc.failingProbe(new SQLException("boom", "08006"));
        Flyway flyway = flywayWith(failing.dataSource(), MigrationVersion.fromVersion("6"));
        assertThatThrownBy(() -> strategy("MANUAL", null).migrate(flyway))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("08006");
        verify(flyway, never()).migrate();

        Flyway noDataSource = flywayWith(null, MigrationVersion.fromVersion("6"));
        assertThatThrownBy(() -> strategy("MANUAL", null).migrate(noDataSource)).isInstanceOf(DatabaseGuardException.class);
        verify(noDataSource, never()).migrate();
    }

    @Test
    void connectionFailureNeverMigrates() throws SQLException {
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("refused", "08001"));
        Flyway flyway = flywayWith(broken, MigrationVersion.fromVersion("6"));
        assertThatThrownBy(() -> strategy("MANUAL", null).migrate(flyway))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("08001");
        verify(flyway, never()).migrate();
    }

    @Test
    void probesFlywayConfiguredDataSourceNotAnotherOne() throws SQLException {
        // 앱 기본 DataSource와 Flyway 전용 DataSource가 다를 때 Flyway 쪽만 검사한다
        DataSource appDataSource = mock(DataSource.class);
        FakeJdbc flywayJdbc = FakeJdbc.answering(FakeJdbc.target("soloproject_manual", "soloproject_manual"));
        Flyway flyway = flywayWith(flywayJdbc.dataSource(), MigrationVersion.fromVersion("6"));

        strategy("MANUAL", null).migrate(flyway);

        assertThat(flywayJdbc.probeCount()).isEqualTo(1);
        verify(appDataSource, never()).getConnection();
    }
}
