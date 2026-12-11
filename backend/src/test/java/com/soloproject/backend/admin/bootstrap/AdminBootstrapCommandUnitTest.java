package com.soloproject.backend.admin.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soloproject.backend.admin.bootstrap.AdminBootstrapCommand.Args;
import com.soloproject.backend.admin.bootstrap.AdminBootstrapCommand.Outcome;
import com.soloproject.backend.admin.bootstrap.AdminBootstrapCommand.UsageException;
import com.soloproject.backend.global.db.DatabaseGuardMode;

/**
 * 단위 테스트 (PX X7, SPEC §10.5 D6, 2026-12-11 결정 B): 최초 관리자 지정 명령의 인수·확인 값·모드 검사, 판정 표, 이메일 가리기, 메인 클래스의 종료 코드.
 * DB에 연결하지 않는다(연결 전 단계에서 끝나는 경로만, unitTest의 DB 금지 설정 아래에서 실행).
 */
class AdminBootstrapCommandUnitTest {

    private static final Set<DatabaseGuardMode> REAL = EnumSet.of(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT);

    private static Args parse(Set<DatabaseGuardMode> allowed, String... argv) {
        return AdminBootstrapCommand.parse(argv, allowed);
    }

    // ------------------------------------------------------------------ 인수

    @Test
    void parsesPreviewAndConfirmedArguments() {
        Args preview = parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:42");
        assertThat(preview).isEqualTo(new Args(DatabaseGuardMode.MANUAL, "soloproject_manual", 42, false));
        Args confirmed = parse(REAL, "--mode=DEVELOPMENT", "--target=soloproject:7", "--confirm=soloproject:7");
        assertThat(confirmed).isEqualTo(new Args(DatabaseGuardMode.DEVELOPMENT, "soloproject", 7, true));
        Args test = parse(EnumSet.of(DatabaseGuardMode.TEST), "--target=soloproject_test:3", "--mode=TEST");
        assertThat(test.mode()).isEqualTo(DatabaseGuardMode.TEST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"soloproject_manual:", ":42", "soloproject_manual:0", "soloproject_manual:-1", "soloproject_manual:01",
            "soloproject_manual:4x", "soloproject_manual: 42", "Soloproject_manual:42", "soloproject_manual:42:1",
            "soloproject_manual", "soloproject_manual:1234567890123456789"})
    void rejectsMalformedTargets(String target) {
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=" + target)).isInstanceOf(UsageException.class);
    }

    @Test
    void rejectsMissingEmptyUnknownAndDuplicateArguments() {
        assertThatThrownBy(() -> AdminBootstrapCommand.parse(new String[0], REAL)).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> AdminBootstrapCommand.parse(null, REAL)).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--target=soloproject_manual:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=", "--target=soloproject_manual:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:1", "--yes=1"))
                .isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:1", "--target=soloproject_manual:2"))
                .isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "soloproject_manual:1")).isInstanceOf(UsageException.class);
    }

    @Test
    void confirmMustMatchTargetExactly() {
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:42", "--confirm=soloproject_manual:43"))
                .isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:42", "--confirm=soloproject:42"))
                .isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:42", "--confirm=soloproject_manual:42 "))
                .isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_manual:42", "--confirm="))
                .isInstanceOf(UsageException.class);
    }

    @Test
    void rejectsUnsupportedModesAndDatabaseModeMismatch() {
        assertThatThrownBy(() -> parse(REAL, "--mode=TEST", "--target=soloproject_test:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=manual", "--target=soloproject_manual:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=PROD", "--target=soloproject:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=DEVELOPMENT", "--target=soloproject_manual:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=soloproject_test:1")).isInstanceOf(UsageException.class);
        assertThatThrownBy(() -> parse(REAL, "--mode=MANUAL", "--target=postgres:1")).isInstanceOf(UsageException.class);
    }

    // ------------------------------------------------------------------ 판정·표시

    @Test
    void decisionTableFollowsSpec() {
        assertThat(AdminBootstrapCommand.decide("ROLE_USER", true, 0, false)).isEqualTo(Outcome.PROMOTED);
        assertThat(AdminBootstrapCommand.decide("ROLE_USER", true, 0, true)).isEqualTo(Outcome.WOULD_PROMOTE);
        assertThat(AdminBootstrapCommand.decide("ROLE_USER", false, 0, false)).isEqualTo(Outcome.NOT_VERIFIED);
        assertThat(AdminBootstrapCommand.decide("ROLE_USER", true, 1, false)).isEqualTo(Outcome.OTHER_ADMIN);
        assertThat(AdminBootstrapCommand.decide("ROLE_ADMIN", true, 1, false)).isEqualTo(Outcome.ALREADY_SOLE_ADMIN);
        assertThat(AdminBootstrapCommand.decide("ROLE_ADMIN", true, 2, false)).isEqualTo(Outcome.OTHER_ADMIN);
        assertThat(Outcome.PROMOTED.exit.code()).isZero();
        assertThat(Outcome.ALREADY_SOLE_ADMIN.exit.code()).isZero();
        assertThat(Outcome.NOT_VERIFIED.exit.code()).isEqualTo(6);
        assertThat(Outcome.OTHER_ADMIN.exit.code()).isEqualTo(7);
        assertThat(Outcome.NOT_FOUND.exit.code()).isEqualTo(5);
    }

    @Test
    void masksEmail() {
        assertThat(AdminBootstrapCommand.maskEmail("dev@example.com")).isEqualTo("d***@e***");
        assertThat(AdminBootstrapCommand.maskEmail("a@b")).isEqualTo("a***@b***");
        assertThat(AdminBootstrapCommand.maskEmail("@x.com")).isEqualTo("***");
        assertThat(AdminBootstrapCommand.maskEmail("nobody")).isEqualTo("***");
        assertThat(AdminBootstrapCommand.maskEmail(null)).isEqualTo("***");
    }

    // ------------------------------------------------------------------ 메인 클래스 종료 코드 (연결 전 단계)

    private static int main(Map<String, String> env, ByteArrayOutputStream buf, String... argv) {
        return AdminBootstrapMain.run(argv, env, new PrintStream(buf, true, StandardCharsets.UTF_8));
    }

    private static final String SECRET = "not-a-real-secret-value";

    @Test
    void mainRejectsBadArgumentsAndTestModeWithUsageExit() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertThat(main(Map.of(), buf)).isEqualTo(2);
        assertThat(main(Map.of(), buf, "--mode=TEST", "--target=soloproject_test:1", "--confirm=soloproject_test:1")).isEqualTo(2);
        assertThat(main(Map.of(), buf, "--mode=MANUAL", "--target=soloproject_manual:1", "--confirm=soloproject_manual:2"))
                .isEqualTo(2);
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("[admin-bootstrap] 인수 오류");
    }

    @Test
    void mainNeedsConnectionVariablesAndNeverPrintsThem() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertThat(main(Map.of(AdminBootstrapMain.ENV_PASSWORD, SECRET), buf, "--mode=MANUAL", "--target=soloproject_manual:1"))
                .isEqualTo(2);
        assertThat(buf.toString(StandardCharsets.UTF_8)).doesNotContain(SECRET);
    }

    @Test
    void mainRefusesNonLocalOrMismatchedTargetsBeforeConnecting() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Map<String, String> h2 = Map.of(AdminBootstrapMain.ENV_URL, "jdbc:h2:mem:soloproject_manual",
                AdminBootstrapMain.ENV_USERNAME, "soloproject_manual", AdminBootstrapMain.ENV_PASSWORD, SECRET);
        assertThat(main(h2, buf, "--mode=MANUAL", "--target=soloproject_manual:1", "--confirm=soloproject_manual:1")).isEqualTo(3);
        Map<String, String> remote = Map.of(AdminBootstrapMain.ENV_URL, "jdbc:other://db.example.com:5432/soloproject_manual",
                AdminBootstrapMain.ENV_USERNAME, "soloproject_manual", AdminBootstrapMain.ENV_PASSWORD, SECRET);
        assertThat(main(remote, buf, "--mode=MANUAL", "--target=soloproject_manual:1")).isEqualTo(3);
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("연결하지 않았습니다").doesNotContain(SECRET, "example.com");
    }
}
