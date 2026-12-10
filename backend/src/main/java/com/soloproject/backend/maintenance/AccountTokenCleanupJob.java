package com.soloproject.backend.maintenance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import com.soloproject.backend.account.AccountTokenRepository;

/**
 * 계정 토큰 정리 (PX X2, SCHEMA §12.2): 사용·폐기·만료 중 가장 이른 시각(더 이상 쓸 수 없게 된 시각)에서 <b>7일이 넘게</b> 지난 행을 지운다.
 * 경계: 그 시각이 {@code now - 7일}보다 이전이면 삭제하고, 정확히 7일이면 남긴다. 아직 쓸 수 있는 토큰(사용·폐기 전·만료 전)은 지우지 않는다.
 * 요청 제한의 DB 기준 건수(최근 1시간)에 필요한 행은 7일보다 훨씬 짧은 범위라 영향이 없다.
 * <p>
 * 자동 실행은 기존 유지보수 스위치({@code app.maintenance.enabled}, 기본 꺼짐)를 따른다. users를 잠그지 않고, 다른 트랜잭션이 잡은 행은
 * 건너뛴다. 배치마다 짧은 문장 하나이며 DB 오류는 그 실행만 끝낸다. 로그에는 건수·예외 타입만 남긴다.
 */
@Component
public class AccountTokenCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(AccountTokenCleanupJob.class);

    /** 확정 보존 기간 (SCHEMA §12.2) */
    public static final Duration RETENTION = Duration.ofDays(7);

    public record RunResult(int batches, int deleted, boolean failed) {
    }

    private final AccountTokenRepository tokens;
    private final Clock clock;

    public AccountTokenCleanupJob(AccountTokenRepository tokens, Clock clock) {
        this.tokens = tokens;
        this.clock = clock;
    }

    public RunResult runOnce(int batchSize, int maxBatches, BooleanSupplier timeLeft) {
        Instant cutoff = clock.instant().minus(RETENTION);
        int batches = 0;
        int deleted = 0;
        boolean failed = false;
        try {
            while (batches < maxBatches && timeLeft.getAsBoolean()) {
                int n = tokens.deleteFinishedBefore(cutoff, batchSize);
                batches++;
                deleted += n;
                if (n < batchSize) {
                    break;
                }
            }
        } catch (DataAccessException e) {
            failed = true;
            log.warn("account token cleanup stopped type={}", e.getClass().getSimpleName());
        }
        log.info("account token cleanup batches={} deleted={} failed={}", batches, deleted, failed);
        return new RunResult(batches, deleted, failed);
    }
}
