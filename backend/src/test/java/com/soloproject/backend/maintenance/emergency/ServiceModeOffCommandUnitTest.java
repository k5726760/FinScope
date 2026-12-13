package com.soloproject.backend.maintenance.emergency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.DatabaseGuardMode;

/**
 * 비상 점검 해제 명령의 인수·종료 코드 (PX X9 E7). DB에 연결하기 전 단계만 확인한다(연결 후 동작은 TEST DB 통합 테스트).
 */
class ServiceModeOffCommandUnitTest {

    private static final EnumSet<DatabaseGuardMode> REAL = EnumSet.of(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT);

    @Test
    void exitCodesAreDocumentedValues() {
        assertThat(ServiceModeOffCommand.Exit.OK.code()).isZero();
        assertThat(ServiceModeOffCommand.Exit.FAILED.code()).isEqualTo(1);
        assertThat(ServiceModeOffCommand.Exit.USAGE.code()).isEqualTo(2);
        assertThat(ServiceModeOffCommand.Exit.DB_GUARD.code()).isEqualTo(3);
        assertThat(ServiceModeOffCommand.Exit.MIGRATION_STATE.code()).isEqualTo(4);
        assertThat(ServiceModeOffCommand.Exit.ROW_MISSING.code()).isEqualTo(5);
        assertThat(ServiceModeOffCommand.Exit.RESOURCE_BUSY.code()).isEqualTo(8);
        assertThat(ServiceModeOffMain.ALLOWED_MODES).containsExactlyInAnyOrder(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT);
    }

    @Test
    void parsesPreviewAndConfirm() {
        ServiceModeOffCommand.Args preview = ServiceModeOffCommand.parse(new String[] {"--mode=MANUAL", "--target=soloproject_manual"}, REAL);
        assertThat(preview.confirmed()).isFalse();
        assertThat(preview.database()).isEqualTo("soloproject_manual");
        ServiceModeOffCommand.Args apply = ServiceModeOffCommand.parse(
                new String[] {"--mode=DEVELOPMENT", "--target=soloproject", "--confirm=soloproject"}, REAL);
        assertThat(apply.confirmed()).isTrue();
        assertThat(apply.mode()).isEqualTo(DatabaseGuardMode.DEVELOPMENT);
    }

    @Test
    void rejectsBadArguments() {
        String[][] bad = {
                {},
                {"--mode=MANUAL"},
                {"--mode=TEST", "--target=soloproject_test"},                                  // TEST 모드는 실제 명령에서 거부
                {"--mode=MANUAL", "--target=soloproject"},                                     // 모드의 DB와 다름
                {"--mode=MANUAL", "--target=soloproject_manual", "--confirm=soloproject"},     // 확인 값 불일치
                {"--mode=MANUAL", "--target=soloproject_manual", "--confirm="},
                {"--mode=MANUAL", "--target=soloproject_manual", "--force=yes"},
                {"--mode=MANUAL", "--target=soloproject_manual", "--target=soloproject_manual"},
                {"--mode=MANUAL", "--target=Soloproject_manual"},
                {"--mode=nope", "--target=soloproject_manual"},
                {"mode=MANUAL"}};
        for (String[] argv : bad) {
            assertThatThrownBy(() -> ServiceModeOffCommand.parse(argv, REAL)).as(String.join(" ", argv))
                    .isInstanceOf(ServiceModeOffCommand.UsageException.class);
        }
    }

    @Test
    void mainStopsBeforeConnectingOnUsageOrMissingEnvironment() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        assertThat(ServiceModeOffMain.run(new String[] {"--mode=TEST", "--target=soloproject_test"}, Map.of(), out)).isEqualTo(2);
        assertThat(ServiceModeOffMain.run(new String[] {"--mode=MANUAL", "--target=soloproject_manual"}, Map.of(), out)).isEqualTo(2);
        assertThat(buf.toString(StandardCharsets.UTF_8)).contains("인수 오류", "DB 접속 환경 변수가 없습니다");
        // 접속 주소·계정이 모드 대상과 다른 경우(종료 코드 3, 연결 전 거부)는 URL 문자열이 있어 DB 태그 테스트
        // ServiceModeOffCommandIntegrationTest#mainRejectsWrongConnectionSettingsBeforeConnecting가 확인한다
    }
}
