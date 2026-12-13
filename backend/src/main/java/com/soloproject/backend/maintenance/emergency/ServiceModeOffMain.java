package com.soloproject.backend.maintenance.emergency;

import java.io.PrintStream;
import java.time.Clock;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.soloproject.backend.global.db.DatabaseGuardMode;

import tools.jackson.databind.json.JsonMapper;

/**
 * 비상 점검 해제 명령 진입점 (SPEC §10.7, PX X9 E7). Gradle {@code serviceModeOff} 작업만 이 클래스를 실행한다(Spring 컨텍스트·웹 서버·스케줄러 없음).
 * 접속 정보는 작업이 넘기는 환경 변수 3개로만 받고 출력하지 않는다. 대상 DB는 명령줄 인수로만 받는다(설정 파일에 저장하지 않는다).
 * 종료 코드: 0 성공(OFF로 바꿈·이미 OFF·미리보기), 1 실패, 2 인수·환경 오류, 3 DB 대상 확인 실패, 4 마이그레이션 상태 불일치, 5 행 없음,
 * 8 잠금 대기 초과.
 */
public final class ServiceModeOffMain {

    public static final String ENV_URL = "SERVICE_MODE_OFF_DB_URL";
    public static final String ENV_USERNAME = "SERVICE_MODE_OFF_DB_USERNAME";
    public static final String ENV_PASSWORD = "SERVICE_MODE_OFF_DB_PASSWORD";
    static final Set<DatabaseGuardMode> ALLOWED_MODES = EnumSet.of(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT);
    private static final Pattern LOCAL_URL =
            Pattern.compile("^jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:5432)?/([a-z][a-z0-9_]*)$");

    private ServiceModeOffMain() {
    }

    public static void main(String[] argv) {
        System.exit(run(argv, System.getenv(), System.out));
    }

    /** DB에 연결하기 전 단계(인수·접속 정보 검사)에서 실패하면 연결하지 않고 종료 코드를 돌려준다 */
    static int run(String[] argv, Map<String, String> env, PrintStream out) {
        ServiceModeOffCommand.Args args;
        try {
            args = ServiceModeOffCommand.parse(argv, ALLOWED_MODES);
        } catch (ServiceModeOffCommand.UsageException e) {
            out.println(ServiceModeOffCommand.PREFIX + "인수 오류: " + e.getMessage());
            return ServiceModeOffCommand.Exit.USAGE.code();
        }
        String url = env.get(ENV_URL);
        String username = env.get(ENV_USERNAME);
        String password = env.get(ENV_PASSWORD);
        if (isBlank(url) || isBlank(username) || isBlank(password)) {
            out.println(ServiceModeOffCommand.PREFIX + "DB 접속 환경 변수가 없습니다(" + ENV_URL + "·" + ENV_USERNAME + "·" + ENV_PASSWORD
                    + ", 값은 출력하지 않음).");
            return ServiceModeOffCommand.Exit.USAGE.code();
        }
        Matcher m = LOCAL_URL.matcher(url);
        if (!m.matches() || !args.database().equals(m.group(3)) || !args.mode().user().equals(username)) {
            out.println(ServiceModeOffCommand.PREFIX + "DB 접속 정보가 " + args.mode() + " 모드 대상(" + args.mode().database() + " / "
                    + args.mode().user() + ", 로컬 5432)과 다릅니다. 연결하지 않았습니다.");
            return ServiceModeOffCommand.Exit.DB_GUARD.code();
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, username, password);
        return new ServiceModeOffCommand(dataSource, Clock.system(ZoneId.of("Asia/Seoul")), out, JsonMapper.builder().build()).run(args);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
