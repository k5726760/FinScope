package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 단위 테스트 (PX X1, SPEC §10.8, AGENTS §2 잠금 대기 제한): SQLSTATE 55P03만 503 RESOURCE_BUSY(Retry-After 5)로 바꾸고,
 * 자동 재시도하지 않으며, 40P01은 기존 교착 재시도 규칙 그대로, 그 밖의 오류는 그대로 다시 던진다. DB 없음.
 */
class AccountLockTimeoutUnitTest {

    private final AccountLockTimeout lockTimeout = new AccountLockTimeout(null, new DeadlockRetry());

    private static SQLException sql(String state) {
        return new SQLException("simulated", state);
    }

    @Test
    void detectsLockNotAvailableAnywhereInTheCauseChainAndNextExceptions() {
        assertThat(AccountLockTimeout.isLockNotAvailable(sql("55P03"))).isTrue();
        assertThat(AccountLockTimeout.isLockNotAvailable(
                new PessimisticLockingFailureException("x", new RuntimeException(sql("55P03"))))).isTrue();
        SQLException batch = sql("XX000");
        batch.setNextException(sql("55P03"));
        assertThat(AccountLockTimeout.isLockNotAvailable(new CannotAcquireLockException("x", batch))).isTrue();
    }

    @Test
    void otherSqlStatesAreNotLockTimeouts() {
        for (String state : new String[] {"40P01", "40001", "57014", "23505", "23514", "08006", null}) {
            assertThat(AccountLockTimeout.isLockNotAvailable(new CannotAcquireLockException("x", sql(state))))
                    .as(String.valueOf(state)).isFalse();
        }
        assertThat(AccountLockTimeout.isLockNotAvailable(new IllegalStateException("no sql"))).isFalse();
        assertThat(AccountLockTimeout.isLockNotAvailable(null)).isFalse();
    }

    @Test
    void lockTimeoutBecomesResourceBusyWithRetryAfterAndIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> lockTimeout.runVoid("logoutAll", () -> {
            attempts.incrementAndGet();
            throw new PessimisticLockingFailureException("lock", sql("55P03"));
        })).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.RESOURCE_BUSY);
            assertThat(e.errorCode().status().value()).isEqualTo(503);
            assertThat(e.retryAfterSeconds()).isEqualTo(5L);
        });
        assertThat(attempts).hasValue(1);   // 자동 재시도 없음
    }

    @Test
    void deadlockKeepsTheExistingSingleRetryAndIsNotResourceBusy() {
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> lockTimeout.runVoid("logoutAll", () -> {
            attempts.incrementAndGet();
            throw new CannotAcquireLockException("deadlock", sql("40P01"));
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(attempts).hasValue(2);   // DeadlockRetry 1회 재시도 (기존 규칙)

        attempts.set(0);
        assertThat(lockTimeout.run("logoutAll", () -> {
            if (attempts.incrementAndGet() == 1) {
                throw new CannotAcquireLockException("deadlock", sql("40P01"));
            }
            return "ok";
        })).isEqualTo("ok");
    }

    @Test
    void otherFailuresAreRethrownUnchanged() {
        RuntimeException[] failures = {new DataIntegrityViolationException("x", sql("23505")),
                new QueryTimeoutException("x", sql("57014")), new IllegalStateException("bug")};
        for (RuntimeException failure : failures) {
            assertThatThrownBy(() -> lockTimeout.runVoid("logoutAll", () -> {
                throw failure;
            })).isSameAs(failure);
        }
        ApiException unauthorized = new ApiException(ErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> lockTimeout.runVoid("logoutAll", () -> {
            throw unauthorized;
        })).isSameAs(unauthorized);
    }

    @Test
    void successPassesThrough() {
        assertThat(lockTimeout.run("logoutAll", () -> 42)).isEqualTo(42);
    }

    @Test
    void applyOutsideATransactionIsADesignError() {
        assertThatThrownBy(lockTimeout::apply).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theStatementIsTransactionLocalFiveSeconds() {
        assertThat(AccountLockTimeout.SET_LOCAL_SQL).isEqualTo("SET LOCAL lock_timeout = '5s'");
        assertThat(AccountLockTimeout.TIMEOUT_SECONDS).isEqualTo(5L);
    }
}
