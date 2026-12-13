package com.soloproject.backend.maintenance.emergency;

import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfoService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.db.DatabaseGuardException;
import com.soloproject.backend.global.db.DatabaseGuardMode;
import com.soloproject.backend.global.db.DatabaseTargetPolicy;
import com.soloproject.backend.global.db.DatabaseTargetProbe;
import com.soloproject.backend.global.db.FlywayTargetAfterConnectCallback;
import com.soloproject.backend.maintenance.ServiceModeRepository;
import com.soloproject.backend.maintenance.ServiceModeRow;

import tools.jackson.databind.json.JsonMapper;

/**
 * 비상 점검 해제 명령 본체 (SPEC §10.7, PX X9 E7). 관리자가 모두 로그인할 수 없을 때 점검 모드를 OFF로만 바꾼다. 웹 서버·스케줄러·Spring
 * 컨텍스트 없이 이 클래스와 직접 만든 DataSource만 쓴다({@link ServiceModeOffMain}).
 * <ul>
 *   <li>대상 확인: 최초 관리자 지정 명령과 같은 {@link DatabaseTargetPolicy}(실제 DB·계정·서버 주소·포트·슈퍼유저 아님)와 Flyway AFTER_CONNECT 검사.
 *       대기 마이그레이션·검증 실패가 있으면 중단한다. migrate·clean·스키마 변경은 하지 않는다.</li>
 *   <li>확인 값이 없으면 미리보기만(읽기만, 잠금·쓰기 없음). 확인 값은 대상 DB 이름과 정확히 같아야 한다.</li>
 *   <li>적용: 한 트랜잭션에서 {@code SET LOCAL lock_timeout = '5s'} → service_mode 행 {@code FOR NO KEY UPDATE} → ON이면 OFF로 바꾸고(문구·종료 예정은
 *       그대로, 변경자 null) {@code SERVICE_MODE_EMERGENCY_OFF} 감사(행위자 null, 요청 ID 없음)를 같은 트랜잭션에 INSERT. 감사가 실패하면 전체 롤백.
 *       이미 OFF면 변경·감사 없음. 행이 없으면 실패(행을 만들지 않는다). 잠금 대기 초과는 실패(재시도 없음).</li>
 *   <li>웹 관리자 변경과 같은 행 잠금으로 직렬화되고 버전이 오른다. 실행 중인 웹 서버는 TTL(3초) 안에 새 값을 읽는다(DB 접근이 정상일 때).</li>
 * </ul>
 */
public final class ServiceModeOffCommand {

    /** 종료 코드. 미리보기는 확인 값을 붙였을 때 나올 결과 코드를 돌려준다(아무것도 바꾸지 않음) */
    public enum Exit {
        OK(0), FAILED(1), USAGE(2), DB_GUARD(3), MIGRATION_STATE(4), ROW_MISSING(5), RESOURCE_BUSY(8);

        private final int code;

        Exit(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    /** 인수 오류 (종료 코드 2). 메시지에는 인수 이름과 규칙만 담는다 */
    public static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public UsageException(String message) {
            super(message);
        }
    }

    public record Args(DatabaseGuardMode mode, String database, boolean confirmed) {
    }

    enum Outcome {
        TURNED_OFF(Exit.OK), ALREADY_OFF(Exit.OK), WOULD_TURN_OFF(Exit.OK), ROW_MISSING(Exit.ROW_MISSING);

        final Exit exit;

        Outcome(Exit exit) {
            this.exit = exit;
        }
    }

    public static final String SOURCE_EMERGENCY = "EMERGENCY_COMMAND";
    static final String TARGET_SERVICE_MODE = "SERVICE_MODE";
    static final String PREFIX = "[service-mode-off] ";
    private static final Pattern DATABASE = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");
    private static final Set<String> KEYS = Set.of("--mode", "--target", "--confirm");

    private final DataSource dataSource;
    private final Clock clock;
    private final PrintStream out;
    private final JdbcTemplate jdbc;
    private final ServiceModeRepository serviceMode;
    private final AdminAuditLogRepository audit;
    private final TransactionTemplate tx;
    private final String[] migrationLocations;

    public ServiceModeOffCommand(DataSource dataSource, Clock clock, PrintStream out, JsonMapper jsonMapper) {
        this(dataSource, clock, out, jsonMapper, "classpath:db/migration");
    }

    /** 마이그레이션 위치를 바꾸는 생성자: 대기 마이그레이션 분기를 TEST DB에서 확인하는 테스트만 쓴다(이 명령은 migrate하지 않는다) */
    ServiceModeOffCommand(DataSource dataSource, Clock clock, PrintStream out, JsonMapper jsonMapper, String... migrationLocations) {
        this.migrationLocations = migrationLocations.clone();
        this.dataSource = dataSource;
        this.clock = clock;
        this.out = out;
        this.jdbc = new JdbcTemplate(dataSource);
        this.serviceMode = new ServiceModeRepository(jdbc);
        this.audit = new AdminAuditLogRepository(jdbc, jsonMapper);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    // ================================================================== 인수

    /**
     * {@code --mode=<MODE> --target=<DB 이름> [--confirm=<DB 이름>]}
     *
     * @param allowedModes 실제 명령은 MANUAL·DEVELOPMENT만. TEST는 자동 테스트가 명령 계약을 확인할 때만 넘긴다
     */
    public static Args parse(String[] argv, Set<DatabaseGuardMode> allowedModes) {
        Map<String, String> values = new HashMap<>();
        if (argv == null || argv.length == 0) {
            throw new UsageException("인수가 없습니다. --mode, --target이 필요합니다.");
        }
        for (String a : argv) {
            int eq = a == null ? -1 : a.indexOf('=');
            if (eq < 0) {
                throw new UsageException("인수는 --이름=값 형식이어야 합니다.");
            }
            String key = a.substring(0, eq);
            if (!KEYS.contains(key)) {
                throw new UsageException("지원하지 않는 인수입니다: " + key);
            }
            if (values.putIfAbsent(key, a.substring(eq + 1)) != null) {
                throw new UsageException("같은 인수를 두 번 줄 수 없습니다: " + key);
            }
        }
        String modeRaw = values.get("--mode");
        if (modeRaw == null || modeRaw.isEmpty()) {
            throw new UsageException("--mode가 필요합니다.");
        }
        DatabaseGuardMode mode;
        try {
            mode = DatabaseGuardMode.require(modeRaw);
        } catch (DatabaseGuardException e) {
            throw new UsageException("--mode 값이 올바르지 않습니다.");
        }
        if (!allowedModes.contains(mode)) {
            throw new UsageException("이 명령은 " + mode + " 모드를 지원하지 않습니다.");
        }
        String target = values.get("--target");
        if (target == null || target.isEmpty()) {
            throw new UsageException("--target이 필요합니다(<DB 이름>).");
        }
        if (!DATABASE.matcher(target).matches()) {
            throw new UsageException("--target 형식은 <DB 이름>입니다.");
        }
        if (!mode.database().equals(target)) {
            throw new UsageException("--target의 DB 이름이 " + mode + " 모드의 DB(" + mode.database() + ")와 다릅니다.");
        }
        String confirm = values.get("--confirm");
        if (confirm != null && !confirm.equals(target)) {
            throw new UsageException("--confirm 값이 --target과 정확히 같지 않습니다.");
        }
        return new Args(mode, target, confirm != null);
    }

    // ================================================================== 실행

    public int run(Args args) {
        try {
            DatabaseTargetPolicy.verifyTarget(args.mode(), DatabaseTargetProbe.observe(dataSource));
        } catch (DatabaseGuardException e) {
            out.println(PREFIX + "DB 연결 대상 확인 실패: " + e.getMessage());
            return Exit.DB_GUARD.code();
        } catch (RuntimeException e) {
            out.println(PREFIX + "DB 연결 대상 확인 실패: " + e.getClass().getSimpleName() + sqlState(e) + ". 아무것도 바뀌지 않았습니다.");
            return Exit.DB_GUARD.code();
        }
        try {
            Optional<String> migrationProblem = migrationProblem(args.mode());
            if (migrationProblem.isPresent()) {
                out.println(PREFIX + "마이그레이션 상태가 맞지 않아 중단합니다: " + migrationProblem.get()
                        + " (이 명령은 migrate·clean을 하지 않습니다)");
                return Exit.MIGRATION_STATE.code();
            }
            out.println(PREFIX + "mode=" + args.mode() + " database=" + args.database()
                    + " confirm=" + (args.confirmed() ? "yes" : "no (preview only)"));
            Outcome outcome = args.confirmed() ? apply() : preview();
            out.println(PREFIX + "result=" + outcome + " exit=" + outcome.exit.code());
            return outcome.exit.code();
        } catch (DatabaseGuardException e) {
            out.println(PREFIX + "DB 연결 대상 확인 실패: " + e.getMessage());
            return Exit.DB_GUARD.code();
        } catch (RuntimeException e) {
            if (hasGuardFailure(e)) {   // Flyway AFTER_CONNECT 콜백의 대상 검사 실패는 Flyway 예외로 감싸져 온다
                out.println(PREFIX + "DB 연결 대상 확인 실패(Flyway 연결). 아무것도 바뀌지 않았습니다.");
                return Exit.DB_GUARD.code();
            }
            if (AccountLockTimeout.isLockNotAvailable(e)) {
                out.println(PREFIX + "잠금 대기 " + AccountLockTimeout.TIMEOUT_SECONDS + "초 초과(55P03). 아무것도 바뀌지 않았습니다. 잠시 뒤 다시 실행하세요.");
                return Exit.RESOURCE_BUSY.code();
            }
            out.println(PREFIX + "실패: " + e.getClass().getSimpleName() + sqlState(e) + ". 아무것도 바뀌지 않았습니다.");
            return Exit.FAILED.code();
        }
    }

    /** 대기 마이그레이션·검증 실패·적용 이력 없음이면 그 요약. Flyway 연결도 AFTER_CONNECT 콜백으로 같은 대상 검사를 거친다 */
    private Optional<String> migrationProblem(DatabaseGuardMode mode) {
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations(migrationLocations)
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .callbacks(new FlywayTargetAfterConnectCallback(mode::name))
                .load();
        MigrationInfoService info = flyway.info();
        if (info.pending().length > 0) {
            return Optional.of("대기 마이그레이션 " + info.pending().length + "개");
        }
        if (info.current() == null) {
            return Optional.of("적용된 마이그레이션 없음");
        }
        if (!flyway.validateWithResult().validationSuccessful) {
            return Optional.of("Flyway 검증 실패");
        }
        return Optional.empty();
    }

    /** 미리보기: 잠금·쓰기 없이 읽기만 한다. 문구 원문은 출력하지 않는다 */
    private Outcome preview() {
        Optional<ServiceModeRow> row = serviceMode.find();
        if (row.isEmpty()) {
            out.println(PREFIX + "service_mode 행이 없습니다. 이 명령은 행을 만들지 않습니다. 아무것도 바꾸지 않았습니다.");
            return Outcome.ROW_MISSING;
        }
        ServiceModeRow r = row.get();
        out.println(PREFIX + "current enabled=" + r.enabled() + " version=" + r.version());
        Outcome expected = r.enabled() ? Outcome.WOULD_TURN_OFF : Outcome.ALREADY_OFF;
        out.println(PREFIX + "preview: " + (r.enabled() ? "확인 값을 붙여 다시 실행하면 점검 모드를 OFF로 바꿉니다." : "이미 OFF입니다(변경 없음).")
                + " 아무것도 바꾸지 않았습니다.");
        return expected;
    }

    private Outcome apply() {
        return tx.execute(status -> {
            jdbc.execute(AccountLockTimeout.SET_LOCAL_SQL);
            Optional<ServiceModeRow> locked = serviceMode.lock();
            if (locked.isEmpty()) {
                status.setRollbackOnly();
                return Outcome.ROW_MISSING;
            }
            ServiceModeRow row = locked.get();
            if (!row.enabled()) {
                status.setRollbackOnly();
                return Outcome.ALREADY_OFF;
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            ServiceModeRow saved = serviceMode.update(false, row.message(), row.expectedEndAt(), null, now, row.version());
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("source", SOURCE_EMERGENCY);   // 요청 ID 없음(웹 요청이 아님)
            detail.put("fromEnabled", true);
            detail.put("toEnabled", false);
            detail.put("changedFields", List.of("enabled"));
            detail.put("version", saved.version());
            audit.insert(null, AdminAuditAction.SERVICE_MODE_EMERGENCY_OFF, TARGET_SERVICE_MODE, ServiceModeRepository.ROW_ID, detail, now);
            return Outcome.TURNED_OFF;
        });
    }

    private static boolean hasGuardFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof DatabaseGuardException) {
                return true;
            }
        }
        return false;
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return " (SQLSTATE " + sql.getSQLState() + ")";
            }
        }
        return "";
    }
}
