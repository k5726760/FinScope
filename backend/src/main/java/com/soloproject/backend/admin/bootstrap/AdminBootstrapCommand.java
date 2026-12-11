package com.soloproject.backend.admin.bootstrap;

import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;
import com.soloproject.backend.admin.RoleChangeProcedure;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.db.DatabaseGuardException;
import com.soloproject.backend.global.db.DatabaseGuardMode;
import com.soloproject.backend.global.db.DatabaseTargetPolicy;
import com.soloproject.backend.global.db.DatabaseTargetProbe;
import com.soloproject.backend.global.db.FlywayTargetAfterConnectCallback;

import tools.jackson.databind.json.JsonMapper;

/**
 * 최초 관리자 지정 명령의 본체 (SPEC §10.5 D6·D7·Q7, PX X7, 2026-12-11 결정 B). 웹 서버·Spring 컨텍스트·스케줄러 없이 주어진 DataSource로만 동작한다.
 * <ol>
 *   <li>인수: {@code --mode=<모드> --target=<DB>:<userId> [--confirm=<DB>:<userId>]}. 대상·확인 값은 인수로만 받는다(환경 변수·기본값 없음).
 *       확인 값은 대상과 정확히 같아야 한다. 대상 DB 이름은 모드의 DB 이름과 같아야 한다.</li>
 *   <li>실제 연결의 DB·계정·슈퍼유저 여부·로컬 주소·포트를 {@link DatabaseTargetPolicy#verifyTarget}으로 확인한다.</li>
 *   <li>대기 마이그레이션이 있거나 검증에 실패하면 거부한다. migrate·clean을 하지 않는다.</li>
 *   <li>확인 값이 없으면 미리보기(대상 id·가린 이메일·가입 시각·인증 여부)만 출력하고 아무것도 바꾸지 않는다.</li>
 *   <li>확인 값이 있으면 역할 변경 API와 같은 잠금·트랜잭션 절차({@link RoleChangeProcedure})로 승격하고 {@code BOOTSTRAP_PROMOTE}
 *       (행위자 NULL)를 같은 트랜잭션에서 기록한다. 이 명령에는 요청 ID가 없으므로 detail에 {@code source = BOOTSTRAP_COMMAND}만 남긴다.</li>
 * </ol>
 * 출력에는 비밀번호·이메일 원문·DB 접속 정보를 넣지 않는다. 예외는 클래스 이름과 SQLSTATE만 출력한다.
 */
public final class AdminBootstrapCommand {

    /** 종료 코드. 미리보기는 확인 값을 붙였을 때 나올 결과 코드를 그대로 돌려준다(아무것도 바꾸지 않음) */
    public enum Exit {
        OK(0), FAILED(1), USAGE(2), DB_GUARD(3), MIGRATION_STATE(4), TARGET_NOT_FOUND(5), TARGET_NOT_VERIFIED(6),
        OTHER_ADMIN_EXISTS(7), RESOURCE_BUSY(8);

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

    public record Args(DatabaseGuardMode mode, String database, long userId, boolean confirmed) {
    }

    /** 결과 */
    enum Outcome {
        PROMOTED(Exit.OK), ALREADY_SOLE_ADMIN(Exit.OK), WOULD_PROMOTE(Exit.OK), NOT_FOUND(Exit.TARGET_NOT_FOUND),
        NOT_VERIFIED(Exit.TARGET_NOT_VERIFIED), OTHER_ADMIN(Exit.OTHER_ADMIN_EXISTS);

        final Exit exit;

        Outcome(Exit exit) {
            this.exit = exit;
        }
    }

    public static final String SOURCE_BOOTSTRAP = "BOOTSTRAP_COMMAND";
    static final String PREFIX = "[admin-bootstrap] ";
    private static final Pattern TARGET = Pattern.compile("^([a-z][a-z0-9_]{0,62}):([1-9][0-9]{0,17})$");
    private static final Set<String> KEYS = Set.of("--mode", "--target", "--confirm");
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final DataSource dataSource;
    private final Clock clock;
    private final PrintStream out;
    private final JdbcTemplate jdbc;
    private final RoleChangeProcedure procedure;
    private final AdminAuditLogRepository audit;
    private final TransactionTemplate tx;

    public AdminBootstrapCommand(DataSource dataSource, Clock clock, PrintStream out, JsonMapper jsonMapper) {
        this.dataSource = dataSource;
        this.clock = clock;
        this.out = out;
        this.jdbc = new JdbcTemplate(dataSource);
        this.procedure = new RoleChangeProcedure(jdbc);
        this.audit = new AdminAuditLogRepository(jdbc, jsonMapper);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    // ================================================================== 인수

    /**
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
            throw new UsageException("--target이 필요합니다(<DB 이름>:<userId>).");
        }
        Matcher m = TARGET.matcher(target);
        if (!m.matches()) {
            throw new UsageException("--target 형식은 <DB 이름>:<양의 정수 userId>입니다.");
        }
        if (!mode.database().equals(m.group(1))) {
            throw new UsageException("--target의 DB 이름이 " + mode + " 모드의 DB(" + mode.database() + ")와 다릅니다.");
        }
        String confirm = values.get("--confirm");
        if (confirm != null && !confirm.equals(target)) {
            throw new UsageException("--confirm 값이 --target과 정확히 같지 않습니다.");
        }
        return new Args(mode, m.group(1), Long.parseLong(m.group(2)), confirm != null);
    }

    // ================================================================== 실행

    public int run(Args args) {
        try {
            DatabaseTargetPolicy.verifyTarget(args.mode(), DatabaseTargetProbe.observe(dataSource));
        } catch (DatabaseGuardException e) {
            out.println(PREFIX + "DB 연결 대상 확인 실패: " + e.getMessage());
            return Exit.DB_GUARD.code();
        }
        try {
            Optional<String> migrationProblem = migrationProblem(args.mode());
            if (migrationProblem.isPresent()) {
                out.println(PREFIX + "마이그레이션 상태가 맞지 않아 중단합니다: " + migrationProblem.get()
                        + " (이 명령은 migrate·clean을 하지 않습니다)");
                return Exit.MIGRATION_STATE.code();
            }
            out.println(PREFIX + "mode=" + args.mode() + " database=" + args.database() + " target userId=" + args.userId()
                    + " confirm=" + (args.confirmed() ? "yes" : "no (preview only)"));
            Outcome outcome = args.confirmed() ? apply(args.userId()) : preview(args.userId());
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

    /** 대기 마이그레이션·검증 실패가 있으면 그 요약. Flyway 연결도 AFTER_CONNECT 콜백으로 같은 대상 검사를 거친다 */
    private Optional<String> migrationProblem(DatabaseGuardMode mode) {
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .callbacks(new FlywayTargetAfterConnectCallback(mode::name))
                .load();
        MigrationInfoService info = flyway.info();
        MigrationInfo[] pending = info.pending();
        if (pending.length > 0) {
            return Optional.of("대기 마이그레이션 " + pending.length + "개");
        }
        if (info.current() == null) {
            return Optional.of("적용된 마이그레이션 없음");
        }
        if (!flyway.validateWithResult().validationSuccessful) {
            return Optional.of("Flyway 검증 실패");
        }
        return Optional.empty();
    }

    /** 미리보기: 잠금·쓰기 없이 읽기만 한다 */
    private Outcome preview(long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT email, role, created_at, email_verified_at FROM users WHERE id = ?", userId);
        if (rows.isEmpty()) {
            out.println(PREFIX + "대상 사용자가 없습니다. 아무것도 바꾸지 않았습니다.");
            return Outcome.NOT_FOUND;
        }
        Map<String, Object> row = rows.get(0);
        boolean verified = row.get("email_verified_at") != null;
        String role = (String) row.get("role");
        long admins = procedure.countAdmins();
        out.println(PREFIX + "target userId=" + userId + " email=" + maskEmail((String) row.get("email"))
                + " createdAt=" + displayTime(row.get("created_at")) + " emailVerified=" + verified + " role=" + role
                + " currentAdmins=" + admins);
        Outcome expected = decide(role, verified, admins, true);
        out.println(PREFIX + "preview: " + switch (expected) {
            case WOULD_PROMOTE -> "확인 값을 붙여 다시 실행하면 이 사용자를 관리자로 지정합니다.";
            case ALREADY_SOLE_ADMIN -> "이미 유일한 관리자입니다(변경 없음).";
            case NOT_VERIFIED -> "이메일 인증을 마치지 않은 사용자는 지정할 수 없습니다.";
            case OTHER_ADMIN -> "다른 관리자가 이미 있어 이 명령으로 지정할 수 없습니다(관리자 API를 쓰세요).";
            default -> expected.name();
        } + " 아무것도 바꾸지 않았습니다.");
        return expected;
    }

    private Outcome apply(long userId) {
        return tx.execute(status -> {
            procedure.applyLockTimeout();
            procedure.lockRoleChange();
            Optional<RoleChangeProcedure.Target> locked = procedure.lockTarget(userId);
            if (locked.isEmpty()) {
                status.setRollbackOnly();
                return Outcome.NOT_FOUND;
            }
            RoleChangeProcedure.Target target = locked.get();
            Outcome outcome = decide(target.role(), target.emailVerified(), procedure.countAdmins(), false);
            if (outcome != Outcome.PROMOTED) {
                status.setRollbackOnly();
                return outcome;
            }
            procedure.updateRoleAndTokenVersion(userId, RoleChangeProcedure.ROLE_ADMIN);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("fromRole", target.role());
            detail.put("toRole", RoleChangeProcedure.ROLE_ADMIN);
            detail.put("source", SOURCE_BOOTSTRAP);   // 요청 ID 없음(웹 요청이 아님)
            audit.insert(null, AdminAuditAction.BOOTSTRAP_PROMOTE, AdminAuditLogRepository.TARGET_USER, userId, detail,
                    clock.instant());
            return Outcome.PROMOTED;
        });
    }

    /**
     * 판정 (SPEC §10.5): 이미 유일한 관리자면 변경 없이 성공 → 다른 관리자가 있으면 거부 → 미인증이면 거부 → 관리자 0명이면 승격.
     */
    static Outcome decide(String role, boolean emailVerified, long admins, boolean preview) {
        if (RoleChangeProcedure.ROLE_ADMIN.equals(role) && admins == 1) {
            return Outcome.ALREADY_SOLE_ADMIN;
        }
        if (admins > 0) {
            return Outcome.OTHER_ADMIN;
        }
        if (!emailVerified) {
            return Outcome.NOT_VERIFIED;
        }
        return preview ? Outcome.WOULD_PROMOTE : Outcome.PROMOTED;
    }

    /** 예 {@code dev@example.com} → {@code d***@e***}. 형식이 이상하면 {@code ***} */
    static String maskEmail(String email) {
        if (email == null) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 0 || at == email.length() - 1) {
            return "***";
        }
        return email.charAt(0) + "***@" + email.charAt(at + 1) + "***";
    }

    private static String displayTime(Object value) {
        if (value instanceof java.sql.Timestamp t) {
            return t.toInstant().truncatedTo(ChronoUnit.SECONDS).atZone(ZONE).toOffsetDateTime().toString();
        }
        if (value instanceof OffsetDateTime o) {
            return o.toInstant().truncatedTo(ChronoUnit.SECONDS).atZone(ZONE).toOffsetDateTime().toString();
        }
        return String.valueOf(value);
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
