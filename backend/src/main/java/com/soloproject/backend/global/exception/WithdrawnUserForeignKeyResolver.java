package com.soloproject.backend.global.exception;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.global.security.AuthenticatedUserToken;

/**
 * 탈퇴와 겹친 진행 중 HTTP 요청의 FK 위반(SQLSTATE 23503)을 401로 바꿀지 판단한다 (PY Y3, SPEC §11.4, 설계 §7.3).
 * <p>
 * 다음을 <b>모두</b> 만족할 때만 true다. 하나라도 아니면 false이고 호출자는 기존대로 공통 500을 준다.
 * <ol>
 *   <li>HTTP 요청의 인증 주체가 요청당 사용자 조회를 통과한 JWT({@link AuthenticatedUserToken})다. 백그라운드 작업(Relay·CSV 워커·유지보수)과
 *       비인증 요청은 보안 문맥이 없으므로 대상이 아니다.</li>
 *   <li>원인 사슬(및 {@link SQLException#getNextException})에 SQLSTATE {@value #FK_VIOLATION_SQLSTATE}인 {@link SQLException}이 있다.</li>
 *   <li>그 예외의 위반 제약 이름이 {@link #USERS_FK_CONSTRAINTS}(users(id)를 참조하는 FK 전부)에 있다. 이름은 PostgreSQL 드라이버의
 *       {@code getServerErrorMessage().getConstraint()}로 읽는다(드라이버는 runtimeOnly 의존성이라 리플렉션. 읽지 못하면 false).
 *       목록이 실제 {@code pg_constraint}와 같은지는 통합 테스트가 확인한다(새 FK 누락 방지).</li>
 *   <li>실패한 트랜잭션이 끝난 <b>뒤</b> 새 읽기 전용 트랜잭션에서 인증 주체의 users 행이 없다. 이 조회가 실패하면 예외가 그대로 나가 500이다
 *       (인증 우회 없음).</li>
 * </ol>
 * 로그에는 단계·SQLSTATE·제약 이름·예외 클래스만 남긴다(메시지·값 없음).
 */
@Component
public class WithdrawnUserForeignKeyResolver {

    public static final String FK_VIOLATION_SQLSTATE = "23503";

    /** users(id)를 참조하는 FK 15개 (V1~V16, 2026-12-16 TEST DB pg_constraint 확인). CASCADE 9 + SET NULL 6 */
    public static final Set<String> USERS_FK_CONSTRAINTS = Set.of(
            "account_tokens_user_id_fkey",
            "admin_audit_logs_actor_user_id_fkey",
            "alerts_user_id_fkey",
            "financial_profiles_user_id_fkey",
            "idempotency_keys_user_id_fkey",
            "import_batches_user_id_fkey",
            "maintenance_windows_created_by_fkey",
            "maintenance_windows_updated_by_fkey",
            "monthly_pattern_snapshots_user_id_fkey",
            "notices_created_by_fkey",
            "notices_updated_by_fkey",
            "outbox_events_user_id_fkey",
            "outbox_recoveries_user_id_fkey",
            "service_mode_updated_by_fkey",
            "transactions_user_id_fkey");

    private static final Logger log = LoggerFactory.getLogger(WithdrawnUserForeignKeyResolver.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnlyNew;

    public WithdrawnUserForeignKeyResolver(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.readOnlyNew = new TransactionTemplate(transactionManager);
        this.readOnlyNew.setReadOnly(true);
        this.readOnlyNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public boolean isWithdrawnUserViolation(DataIntegrityViolationException e) {
        Optional<Long> principal = authenticatedUserId(SecurityContextHolder.getContext().getAuthentication());
        if (principal.isEmpty()) {
            return false;
        }
        Optional<SQLException> fk = findForeignKeyViolation(e);
        if (fk.isEmpty()) {
            return false;
        }
        String constraint = constraintName(fk.get()).orElse(null);
        if (constraint == null || !USERS_FK_CONSTRAINTS.contains(constraint)) {
            log.warn("fk violation not mapped step=constraint sqlstate={} constraint={} type={}", FK_VIOLATION_SQLSTATE,
                    constraint, e.getClass().getSimpleName());
            return false;
        }
        long userId = principal.get();
        Boolean exists = readOnlyNew.execute(status ->
                jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?)", Boolean.class, userId));
        if (!Boolean.FALSE.equals(exists)) {
            log.warn("fk violation not mapped step=user-exists sqlstate={} constraint={} type={}", FK_VIOLATION_SQLSTATE,
                    constraint, e.getClass().getSimpleName());
            return false;
        }
        log.info("fk violation after withdrawal mapped to 401 sqlstate={} constraint={} type={}", FK_VIOLATION_SQLSTATE,
                constraint, e.getClass().getSimpleName());
        return true;
    }

    static Optional<Long> authenticatedUserId(Authentication authentication) {
        if (!(authentication instanceof AuthenticatedUserToken token) || !token.isAuthenticated()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(token.getName()));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    static Optional<SQLException> findForeignKeyViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (FK_VIOLATION_SQLSTATE.equals(s.getSQLState())) {
                        return Optional.of(s);
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** PostgreSQL 드라이버 예외의 위반 제약 이름. 드라이버 예외가 아니거나 읽지 못하면 빈 값(→ 500, fail-closed) */
    static Optional<String> constraintName(SQLException e) {
        try {
            Method server = e.getClass().getMethod("getServerErrorMessage");
            Object message = server.invoke(e);
            if (message == null) {
                return Optional.empty();
            }
            Object name = message.getClass().getMethod("getConstraint").invoke(message);
            return name instanceof String s ? Optional.of(s) : Optional.empty();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return Optional.empty();
        }
    }
}
