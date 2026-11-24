package com.soloproject.backend.global.db;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * API 요청의 교착 상태 1회 재시도 (AGENTS §2, SPEC §3.0).
 * <ul>
 *   <li>재시도 대상은 PostgreSQL이 교착 상태로 중단시킨 트랜잭션(SQLSTATE {@code 40P01})뿐이다. 원인 사슬에서 이 코드를 찾는다.
 *       잠금 대기 시간 초과(55P03), 직렬화 실패(40001), 제약 위반, 버전 충돌, 입력 오류는 재시도하지 않는다.</li>
 *   <li>트랜잭션 경계(@Transactional 서비스 메서드) <b>바깥</b>에서 호출한다. 첫 시도는 서비스 프록시를 빠져나오면서 이미 완전히 롤백되었고,
 *       재시도는 새 트랜잭션으로 처음부터(멱등성 키 선점부터) 다시 실행한다. 그래서 거래·버전·키·이벤트가 두 번 생기지 않는다.</li>
 *   <li>재시도는 최대 1회. 두 번째도 실패하면 예외를 그대로 던져 500 INTERNAL_ERROR가 된다.</li>
 *   <li>잠금 순서(users 행 먼저)는 그대로다. 이 재시도는 순서를 지켜도 남는 예외 상황을 위한 안전장치다.</li>
 * </ul>
 */
@Component
public class DeadlockRetry {

    public static final String DEADLOCK_SQLSTATE = "40P01";
    public static final int MAX_RETRIES = 1;

    private static final Logger log = LoggerFactory.getLogger(DeadlockRetry.class);

    private final AtomicLong retries = new AtomicLong();
    private final AtomicLong exhausted = new AtomicLong();

    public <T> T run(String operation, Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // 트랜잭션 안에서 재시도하면 abort된 트랜잭션을 이어 쓰게 된다 → 설계 오류로 즉시 알린다
            throw new IllegalStateException("DeadlockRetry must be called outside a transaction: " + operation);
        }
        try {
            return work.get();
        } catch (RuntimeException first) {
            if (!isDeadlock(first)) {
                throw first;
            }
            retries.incrementAndGet();
            log.warn("Deadlock detected (SQLSTATE 40P01), retrying once: operation={}", operation);
            try {
                return work.get();
            } catch (RuntimeException second) {
                if (isDeadlock(second)) {
                    exhausted.incrementAndGet();
                    log.error("Deadlock persisted after {} retry: operation={}", MAX_RETRIES, operation);
                }
                throw second;
            }
        }
    }

    public void runVoid(String operation, Runnable work) {
        run(operation, () -> {
            work.run();
            return null;
        });
    }

    /** 원인 사슬에 SQLSTATE 40P01인 SQLException이 있으면 교착 상태 */
    public static boolean isDeadlock(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (DEADLOCK_SQLSTATE.equals(s.getSQLState())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 재시도한 횟수 (운영 지표·테스트용) */
    public long retryCount() {
        return retries.get();
    }

    /** 재시도 후에도 교착 상태로 실패한 횟수 */
    public long exhaustedCount() {
        return exhausted.get();
    }
}
