package com.soloproject.backend.admin.bootstrap;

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
 * 최초 관리자 지정 전용 메인 클래스 (SPEC §10.5, PX X7). Gradle {@code adminBootstrap} 작업이 실행한다. 웹 서버·Spring 컨텍스트·스케줄러를 띄우지
 * 않는다. 실제 실행은 MANUAL·DEVELOPMENT 모드만 허용한다(TEST는 자동 테스트가 {@link AdminBootstrapCommand}를 직접 부를 때만).
 * <ul>
 *   <li>대상·확인 값: 명령줄 인수({@code --target}·{@code --confirm})로만. Gradle 작업이 {@code -PadminBootstrap}·{@code -PadminBootstrapConfirm}
 *       명령줄 값만 넘긴다.</li>
 *   <li>DB 접속: 환경 변수 {@code ADMIN_BOOTSTRAP_DB_URL}·{@code ADMIN_BOOTSTRAP_DB_USERNAME}·{@code ADMIN_BOOTSTRAP_DB_PASSWORD}(Gradle 작업이
 *       모드별 환경 파일에서 넘긴다). URL은 로컬 PostgreSQL이고 DB 이름·계정이 모드 값과 같아야 연결을 시도한다.</li>
 * </ul>
 */
public final class AdminBootstrapMain {

    public static final String ENV_URL = "ADMIN_BOOTSTRAP_DB_URL";
    public static final String ENV_USERNAME = "ADMIN_BOOTSTRAP_DB_USERNAME";
    public static final String ENV_PASSWORD = "ADMIN_BOOTSTRAP_DB_PASSWORD";
    static final Set<DatabaseGuardMode> ALLOWED_MODES = EnumSet.of(DatabaseGuardMode.MANUAL, DatabaseGuardMode.DEVELOPMENT);
    private static final Pattern LOCAL_URL =
            Pattern.compile("^jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:5432)?/([a-z][a-z0-9_]*)$");

    private AdminBootstrapMain() {
    }

    public static void main(String[] argv) {
        System.exit(run(argv, System.getenv(), System.out));
    }

    /** DB에 연결하기 전 단계(인수·접속 정보 검사)에서 실패하면 연결하지 않고 종료 코드를 돌려준다 */
    static int run(String[] argv, Map<String, String> env, PrintStream out) {
        AdminBootstrapCommand.Args args;
        try {
            args = AdminBootstrapCommand.parse(argv, ALLOWED_MODES);
        } catch (AdminBootstrapCommand.UsageException e) {
            out.println(AdminBootstrapCommand.PREFIX + "인수 오류: " + e.getMessage());
            return AdminBootstrapCommand.Exit.USAGE.code();
        }
        String url = env.get(ENV_URL);
        String username = env.get(ENV_USERNAME);
        String password = env.get(ENV_PASSWORD);
        if (isBlank(url) || isBlank(username) || isBlank(password)) {
            out.println(AdminBootstrapCommand.PREFIX + "DB 접속 환경 변수가 없습니다(" + ENV_URL + "·" + ENV_USERNAME + "·" + ENV_PASSWORD
                    + ", 값은 출력하지 않음).");
            return AdminBootstrapCommand.Exit.USAGE.code();
        }
        Matcher m = LOCAL_URL.matcher(url);
        if (!m.matches() || !args.database().equals(m.group(3)) || !args.mode().user().equals(username)) {
            out.println(AdminBootstrapCommand.PREFIX + "DB 접속 정보가 " + args.mode() + " 모드 대상(" + args.mode().database() + " / "
                    + args.mode().user() + ", 로컬 5432)과 다릅니다. 연결하지 않았습니다.");
            return AdminBootstrapCommand.Exit.DB_GUARD.code();
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, username, password);
        return new AdminBootstrapCommand(dataSource, Clock.system(ZoneId.of("Asia/Seoul")), out, JsonMapper.builder().build())
                .run(args);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
