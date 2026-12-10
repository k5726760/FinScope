package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import com.soloproject.backend.account.AccountTokenRepository;

/** PX X2 토큰 정리 작업의 경계·배치 제어 (SCHEMA §12.2). 저장소는 모의 객체다. 실제 삭제 조건은 통합 테스트가 검증한다. */
class AccountTokenCleanupJobUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");

    private final AccountTokenRepository repo = mock(AccountTokenRepository.class);
    private final AccountTokenCleanupJob job = new AccountTokenCleanupJob(repo, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void cutoffIsExactlySevenDaysBeforeNow() {
        assertThat(AccountTokenCleanupJob.RETENTION).isEqualTo(Duration.ofDays(7));
        when(repo.deleteFinishedBefore(eq(NOW.minus(Duration.ofDays(7))), anyInt())).thenReturn(0);
        assertThat(job.runOnce(100, 5, () -> true).deleted()).isZero();
        verify(repo).deleteFinishedBefore(NOW.minus(Duration.ofDays(7)), 100);
    }

    @Test
    void stopsWhenABatchIsNotFullOrTheBatchLimitIsReached() {
        when(repo.deleteFinishedBefore(eq(NOW.minus(Duration.ofDays(7))), anyInt())).thenReturn(10, 10, 3);
        assertThat(job.runOnce(10, 50, () -> true)).isEqualTo(new AccountTokenCleanupJob.RunResult(3, 23, false));

        AccountTokenRepository full = mock(AccountTokenRepository.class);
        when(full.deleteFinishedBefore(eq(NOW.minus(Duration.ofDays(7))), anyInt())).thenReturn(10);
        assertThat(new AccountTokenCleanupJob(full, Clock.fixed(NOW, ZoneOffset.UTC)).runOnce(10, 4, () -> true))
                .isEqualTo(new AccountTokenCleanupJob.RunResult(4, 40, false));
        verify(full, times(4)).deleteFinishedBefore(NOW.minus(Duration.ofDays(7)), 10);
    }

    @Test
    void dataAccessFailureEndsOnlyThisRun() {
        when(repo.deleteFinishedBefore(eq(NOW.minus(Duration.ofDays(7))), anyInt()))
                .thenReturn(10).thenThrow(new QueryTimeoutException("timeout"));
        assertThat(job.runOnce(10, 50, () -> true)).isEqualTo(new AccountTokenCleanupJob.RunResult(1, 10, true));
    }

    @Test
    void noTimeLeftMeansNoQuery() {
        assertThat(job.runOnce(10, 50, () -> false)).isEqualTo(new AccountTokenCleanupJob.RunResult(0, 0, false));
        verify(repo, times(0)).deleteFinishedBefore(eq(NOW.minus(Duration.ofDays(7))), anyInt());
    }
}
