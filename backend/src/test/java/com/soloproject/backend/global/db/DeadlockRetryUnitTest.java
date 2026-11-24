package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/** 단위 테스트 (모의 예외): 교착 상태(40P01)만 1회 재시도하고 나머지는 그대로 던진다 */
class DeadlockRetryUnitTest {

    private final DeadlockRetry retry = new DeadlockRetry();

    static RuntimeException deadlock() {
        return new CannotAcquireLockException("could not execute statement",
                new SQLException("ERROR: deadlock detected", "40P01"));
    }

    @Test
    void retriesOnceAfterDeadlockAndSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        String result = retry.run("op", () -> {
            if (calls.incrementAndGet() == 1) {
                throw deadlock();
            }
            return "ok";
        });
        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
        assertThat(retry.retryCount()).isEqualTo(1);
        assertThat(retry.exhaustedCount()).isZero();
    }

    @Test
    void secondDeadlockIsThrownWithoutThirdAttempt() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> retry.run("op", () -> {
            calls.incrementAndGet();
            throw deadlock();
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls).hasValue(2);
        assertThat(retry.exhaustedCount()).isEqualTo(1);
    }

    @Test
    void nonDeadlockErrorsAreNotRetried() {
        List<RuntimeException> errors = List.of(
                new CannotAcquireLockException("lock timeout", new SQLException("lock not available", "55P03")),
                new PessimisticLockingFailureException("serialization", new SQLException("could not serialize", "40001")),
                new DataIntegrityViolationException("dup", new SQLException("duplicate key", "23505")),
                new ObjectOptimisticLockingFailureException(Object.class, 1L),
                new ApiException(ErrorCode.CONCURRENT_MODIFICATION),
                ApiException.invalid("amount", "bad"),
                new IllegalStateException("boom"));
        for (RuntimeException e : errors) {
            AtomicInteger calls = new AtomicInteger();
            assertThatThrownBy(() -> retry.run("op", () -> {
                calls.incrementAndGet();
                throw e;
            })).isSameAs(e);
            assertThat(calls).as(e.toString()).hasValue(1);
        }
        assertThat(retry.retryCount()).isZero();
    }

    @Test
    void detectsDeadlockDeepInCauseChainAndInNextException() {
        SQLException next = new SQLException("batch");
        next.setNextException(new SQLException("deadlock detected", "40P01"));
        assertThat(DeadlockRetry.isDeadlock(new RuntimeException(new RuntimeException(deadlock())))).isTrue();
        assertThat(DeadlockRetry.isDeadlock(new RuntimeException(next))).isTrue();
        assertThat(DeadlockRetry.isDeadlock(new RuntimeException("40P01 in message only"))).isFalse();
    }
}
