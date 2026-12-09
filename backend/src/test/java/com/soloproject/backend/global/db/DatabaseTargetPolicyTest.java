package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.soloproject.backend.global.db.DatabaseTargetPolicy.MigrationApproval;
import com.soloproject.backend.global.db.DatabaseTargetPolicy.PendingMigration;
import com.soloproject.backend.global.db.DatabaseTargetProbe.Observation;

/** 연결 대상·마이그레이션 승인 판정 (순수 Java, DB·Spring 없음, 2026-12-08). */
class DatabaseTargetPolicyTest {

    private static Observation obs(String db, String current, String session, boolean currentSuper, boolean sessionSuper,
                                   String address, Integer port) {
        return new Observation(db, current, session, currentSuper, sessionSuper, address, port);
    }

    private static Observation manual() {
        return FakeJdbc.target("soloproject_manual", "soloproject_manual");
    }

    private static PendingMigration v(String version) {
        return new PendingMigration(MigrationVersion.fromVersion(version), "m" + version);
    }

    private static List<PendingMigration> pending(String... versions) {
        return java.util.Arrays.stream(versions).map(DatabaseTargetPolicyTest::v).toList();
    }

    // ---- 모드 ----

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "manual", "Manual", " MANUAL", "PRODUCTION", "DEV"})
    void modeMissingOrInvalidIsRejected(String raw) {
        assertThatThrownBy(() -> DatabaseGuardMode.require(raw)).isInstanceOf(DatabaseGuardException.class)
                .hasMessageContaining(DatabaseGuardMode.MODE_PROPERTY);
    }

    @Test
    void modeConstantsAreFixedInCode() {
        assertThat(DatabaseGuardMode.require("DEVELOPMENT")).extracting(DatabaseGuardMode::database, DatabaseGuardMode::user)
                .containsExactly("soloproject", "soloproject_app");
        assertThat(DatabaseGuardMode.require("MANUAL")).extracting(DatabaseGuardMode::database, DatabaseGuardMode::user)
                .containsExactly("soloproject_manual", "soloproject_manual");
        assertThat(DatabaseGuardMode.require("TEST")).extracting(DatabaseGuardMode::database, DatabaseGuardMode::user)
                .containsExactly("soloproject_test", "soloproject_test");
    }

    // ---- 연결 대상 ----

    @Test
    void manualTargetAllowedOnIpv4AndIpv6Loopback() {
        assertThatCode(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL, manual())).doesNotThrowAnyException();
        assertThatCode(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_manual", "soloproject_manual", false, false, "::1", 5432)))
                .doesNotThrowAnyException();
    }

    @Test
    void developmentDatabaseRejectedInManualMode() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                FakeJdbc.target("soloproject", "soloproject_app")))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("DB soloproject ≠ soloproject_manual");
    }

    @Test
    void testDatabaseRejectedInManualAndDevelopmentMode() {
        Observation test = FakeJdbc.target("soloproject_test", "soloproject_test");
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL, test))
                .isInstanceOf(DatabaseGuardException.class);
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.DEVELOPMENT, test))
                .isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void manualDatabaseRejectedInTestMode() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.TEST, manual()))
                .isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void wrongAccountRejected() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_app", "soloproject_app", false, false, "127.0.0.1", 5432)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("current_user soloproject_app");
    }

    @Test
    void sessionUserMismatchRejected() {
        // SET ROLE 등으로 current_user만 맞춘 경우
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_manual", "postgres", false, true, "127.0.0.1", 5432)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("session_user postgres")
                .hasMessageContaining("슈퍼유저");
    }

    @Test
    void superuserRejectedEvenWithExpectedNames() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_manual", "soloproject_manual", true, true, "127.0.0.1", 5432)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("슈퍼유저");
    }

    @Test
    void sameDatabaseNameOnOtherServerOrPortRejected() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_manual", "soloproject_manual", false, false, "192.168.0.10", 5432)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("192.168.0.10");
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                obs("soloproject_manual", "soloproject_manual", "soloproject_manual", false, false, "127.0.0.1", 5433)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("5433");
    }

    @Test
    void anyUnknownValueRejected() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL, null))
                .isInstanceOf(DatabaseGuardException.class);
        // 유닉스 소켓(주소·포트 NULL), 역할 정보 없음
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                new Observation("soloproject_manual", "soloproject_manual", "soloproject_manual", false, false, null, null)))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("모두 확인하지 못했습니다");
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyTarget(DatabaseGuardMode.MANUAL,
                new Observation("soloproject_manual", "soloproject_manual", "soloproject_manual", null, false, "127.0.0.1", 5432)))
                .isInstanceOf(DatabaseGuardException.class);
    }

    // ---- 승인값 형식 ----

    @Test
    void approvalParsing() {
        assertThat(DatabaseTargetPolicy.parseApproval(null)).isNull();
        assertThat(DatabaseTargetPolicy.parseApproval("")).isNull();
        MigrationApproval a = DatabaseTargetPolicy.parseApproval("soloproject_manual:6");
        assertThat(a.database()).isEqualTo("soloproject_manual");
        assertThat(a.version()).isEqualTo(MigrationVersion.fromVersion("6"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"soloproject_manual", "soloproject_manual:", ":6", "soloproject_manual:v6", "Soloproject:6",
            "soloproject_manual:6;x", " soloproject_manual:6", "soloproject_manual:6:7"})
    void malformedApprovalRejected(String raw) {
        assertThatThrownBy(() -> DatabaseTargetPolicy.parseApproval(raw)).isInstanceOf(DatabaseGuardException.class);
    }

    // ---- 대기 마이그레이션 승인 ----

    @ParameterizedTest
    @EnumSource(value = DatabaseGuardMode.class, names = {"DEVELOPMENT", "MANUAL"})
    void noPendingAndNoApprovalAllowed(DatabaseGuardMode mode) {
        assertThatCode(() -> DatabaseTargetPolicy.verifyMigrations(mode, mode.database(), MigrationVersion.fromVersion("6"),
                List.of(), null)).doesNotThrowAnyException();
    }

    @Test
    void pendingWithoutApprovalRejectedOnDevelopmentDatabase() {
        // 2026-12-08 사고와 같은 상황: 개발 DB에서 V3~V6 대기
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.DEVELOPMENT, "soloproject",
                MigrationVersion.fromVersion("2"), pending("3", "4", "5", "6"), null))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("승인되지 않은 대기 마이그레이션")
                .hasMessageContaining("[3, 4, 5, 6]");
    }

    @Test
    void manualFirstMigrationWithExactApprovalAllowed() {
        assertThatCode(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual", null,
                pending("1", "2", "3", "4", "5", "6"), DatabaseTargetPolicy.parseApproval("soloproject_manual:6")))
                .doesNotThrowAnyException();
    }

    @Test
    void manualFirstMigrationWithoutApprovalRejected() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual", null,
                pending("1", "2", "3", "4", "5", "6"), null)).isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void approvalForOtherDatabaseRejected() {
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual", null,
                pending("1"), DatabaseTargetPolicy.parseApproval("soloproject:1")))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("승인값의 DB(soloproject)");
        // 대기 목록이 없어도 다른 DB의 승인값은 거부
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.DEVELOPMENT, "soloproject",
                MigrationVersion.fromVersion("6"), List.of(), DatabaseTargetPolicy.parseApproval("soloproject_manual:6")))
                .isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void approvalScopeExceededRejected() {
        // V7이 새로 생겼는데 이전 승인값 :6을 재사용
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual",
                MigrationVersion.fromVersion("6"), pending("7"), DatabaseTargetPolicy.parseApproval("soloproject_manual:6")))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("승인 범위");
    }

    @Test
    void approvalBeyondPendingRejected() {
        // 승인 :7인데 실제 대기 목록은 6까지(예상과 다른 상태)
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual", null,
                pending("1", "2", "3", "4", "5", "6"), DatabaseTargetPolicy.parseApproval("soloproject_manual:7")))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("마지막 버전(6)");
    }

    @Test
    void unexpectedRepeatableMigrationRejected() {
        List<PendingMigration> withRepeatable = List.of(v("6"), new PendingMigration(null, "refresh view"));
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual",
                MigrationVersion.fromVersion("5"), withRepeatable, DatabaseTargetPolicy.parseApproval("soloproject_manual:6")))
                .isInstanceOf(DatabaseGuardException.class).hasMessageContaining("반복");
    }

    @Test
    void reusedApprovalOnUpToDateDatabaseAllowedOnlyForSameVersion() {
        // 한계(문서화): 같은 승인값을 다시 넘겨도 이미 V6이면 통과(변경 없음)
        assertThatCode(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual",
                MigrationVersion.fromVersion("6"), List.of(), DatabaseTargetPolicy.parseApproval("soloproject_manual:6")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.MANUAL, "soloproject_manual",
                MigrationVersion.fromVersion("6"), List.of(), DatabaseTargetPolicy.parseApproval("soloproject_manual:5")))
                .isInstanceOf(DatabaseGuardException.class);
    }

    @Test
    void testModeAllowsPendingButRejectsApprovalValue() {
        assertThatCode(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.TEST, "soloproject_test", null,
                pending("1", "2", "3", "4", "5", "6"), null)).doesNotThrowAnyException();
        assertThatThrownBy(() -> DatabaseTargetPolicy.verifyMigrations(DatabaseGuardMode.TEST, "soloproject_test", null,
                pending("1"), DatabaseTargetPolicy.parseApproval("soloproject_test:1")))
                .isInstanceOf(DatabaseGuardException.class);
    }
}
