package com.soloproject.backend.global.db;

import java.sql.SQLException;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * PX 계정·역할 트랜잭션의 잠금 대기 제한 (SPEC §10.8, AGENTS §2 "잠금 대기 제한", PX X1부터).
 * <ul>
 *   <li>{@link #apply()}: 트랜잭션의 <b>첫 문장</b>으로 {@code SET LOCAL lock_timeout = '5s'}를 실행한다. 그 트랜잭션 안의 잠금 대기
 *       하나하나에 적용되고 트랜잭션이 끝나면 풀린다. DB 전체 기본값과 기존 CSV 적재·분석 저장·프로필 트랜잭션은 바꾸지 않는다.</li>
 *   <li>{@link #run}: 트랜잭션 <b>바깥</b>(컨트롤러)에서 서비스 호출을 감싼다. 원인 사슬(및 {@link SQLException#getNextException})의
 *       SQLSTATE가 {@code 55P03}일 때만, 서비스 트랜잭션이 이미 전체 롤백된 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}로 바꾼다.
 *       자동 재시도하지 않는다. 다른 SQL 오류는 그대로 다시 던진다(기존 규칙). {@code 40P01}은 기존 {@link DeadlockRetry}가 1회 재시도한다.</li>
 * </ul>
 */
@Component
public class AccountLockTimeout {

    public static final String LOCK_NOT_AVAILABLE_SQLSTATE = "55P03";
    public static final long TIMEOUT_SECONDS = 5;
    public static final String SET_LOCAL_SQL = "SET LOCAL lock_timeout = '5s'";

    private final JdbcTemplate jdbc;
    private final DeadlockRetry deadlockRetry;

    public AccountLockTimeout(JdbcTemplate jdbc, DeadlockRetry deadlockRetry) {
        this.jdbc = jdbc;
        this.deadlockRetry = deadlockRetry;
    }

    /** 현재 트랜잭션의 잠금 대기 제한. 트랜잭션 밖에서 부르면 SET LOCAL이 효과가 없으므로 설계 오류로 즉시 알린다 */
    public void apply() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("AccountLockTimeout.apply must be called inside a transaction");
        }
        jdbc.execute(SET_LOCAL_SQL);
    }

    /** 트랜잭션 바깥에서 계정 트랜잭션을 실행한다. 55P03만 503 RESOURCE_BUSY로 바꾼다 */
    public <T> T run(String operation, Supplier<T> work) {
        try {
            return deadlockRetry.run(operation, work);
        } catch (RuntimeException e) {
            if (isLockNotAvailable(e)) {
                throw ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, TIMEOUT_SECONDS);
            }
            throw e;
        }
    }

    public void runVoid(String operation, Runnable work) {
        run(operation, () -> {
            work.run();
            return null;
        });
    }

    /** 원인 사슬에 SQLSTATE 55P03(lock_not_available)인 SQLException이 있으면 true. getNextException도 따라간다 */
    public static boolean isLockNotAvailable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (LOCK_NOT_AVAILABLE_SQLSTATE.equals(s.getSQLState())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
