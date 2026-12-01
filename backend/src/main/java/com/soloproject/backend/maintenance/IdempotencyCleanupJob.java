package com.soloproject.backend.maintenance;

import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import com.soloproject.backend.idempotency.IdempotencyStore;

/**
 * 만료된 멱등성 키 정리 (SPEC §2.4, P5 5-8 M9). 기존 {@link IdempotencyStore#purgeExpired}(MATERIALIZED CTE, 만료 조건,
 * 오래된 순, 복합 키, {@code FOR UPDATE SKIP LOCKED})를 그대로 부르고 반복 횟수만 여기서 제한한다
 * ({@code purgeAllExpired}는 반복 상한이 없어 쓰지 않는다). 짧은 배치(잠긴 행을 건너뛴 경우 포함)나 0건이면 끝내고,
 * 남은 행은 다음 실행이 지운다. DB 오류는 그 실행만 끝낸다.
 */
@Component
public class IdempotencyCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupJob.class);

    public record RunResult(int batches, int deleted, boolean failed) {
    }

    private final IdempotencyStore store;

    public IdempotencyCleanupJob(IdempotencyStore store) {
        this.store = store;
    }

    public RunResult runOnce(int batchSize, int maxBatches, BooleanSupplier timeLeft) {
        int batches = 0;
        int deleted = 0;
        boolean failed = false;
        try {
            while (batches < maxBatches && timeLeft.getAsBoolean()) {
                int n = store.purgeExpired(batchSize);
                batches++;
                deleted += n;
                if (n < batchSize) {
                    break;
                }
            }
        } catch (DataAccessException e) {
            failed = true;
            log.warn("idempotency cleanup stopped type={}", e.getClass().getSimpleName());
        }
        log.info("idempotency cleanup batches={} deleted={} failed={}", batches, deleted, failed);
        return new RunResult(batches, deleted, failed);
    }
}
