package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * PX X2 계정 토큰 정리 (SCHEMA §12.2: 만료·사용·폐기 중 가장 이른 시각에서 7일 넘게 지난 행만 삭제). 정확히 7일은 남긴다.
 * 쓸 수 있는 토큰과 최근 발급 기록은 지우지 않는다. 자동 실행 스위치는 건드리지 않고 작업을 직접 부른다.
 */
@Import(MutableClock.Config.class)
class AccountTokenCleanupJobIntegrationTest extends PostgresIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");
    private static final String CUTOFF = "2026-12-13T00:00:00Z";   // NOW - 7일

    @Autowired private AccountTokenCleanupJob job;
    @Autowired private MutableClock clock;

    private long userId;
    private int seq;

    @BeforeEach
    void setUp() {
        clock.set(NOW);
        userId = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) VALUES "
                + "('cleanup@example.com', '$2a$10$x', 'ROLE_USER') RETURNING id", Long.class);
    }

    /** 끝난 토큰(사용·폐기)은 목적이 같아도 여러 개 있을 수 있다. 활성 토큰은 목적당 하나 */
    private long row(String purpose, String created, String expires, String used, String revoked) {
        String hash = String.format("%064x", ++seq);
        return jdbcTemplate.queryForObject("""
                INSERT INTO account_tokens (user_id, purpose, token_hash, created_at, expires_at, used_at, revoked_at)
                VALUES (?, ?, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz, ?::timestamptz) RETURNING id
                """, Long.class, userId, purpose, hash, created, expires, used, revoked);
    }

    @Test
    void deletesOnlyRowsFinishedMoreThanSevenDaysAgo() {
        long expiredOld = row("PASSWORD_RESET", "2026-12-12T23:00:00Z", "2026-12-12T23:15:00Z", null,
                "2026-12-12T23:59:59Z");
        long usedJustBefore = row("PASSWORD_RESET", "2026-12-12T23:50:00Z", "2026-12-13T00:05:00Z",
                "2026-12-12T23:59:59.999999Z", null);
        long usedExactlySevenDays = row("PASSWORD_RESET", "2026-12-12T23:55:00Z", "2026-12-13T00:10:00Z", CUTOFF, null);
        long revokedRecent = row("PASSWORD_RESET", "2026-12-19T00:00:00Z", "2026-12-19T00:15:00Z", null,
                "2026-12-19T00:01:00Z");
        long verificationRevokedOld = row("EMAIL_VERIFICATION", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", null,
                "2026-12-01T01:00:00Z");
        // 사용·폐기 전이고 만료가 7일보다 더 지남: 더 이상 쓸 수 없으므로 삭제 대상
        long activeButExpiredLongAgo = row("EMAIL_VERIFICATION", "2026-12-05T00:00:00Z", "2026-12-06T00:00:00Z",
                null, null);
        // 아직 쓸 수 있는 활성 토큰
        long usable = row("PASSWORD_RESET", "2026-12-19T23:55:00Z", "2026-12-20T00:10:00Z", null, null);

        AccountTokenCleanupJob.RunResult r = job.runOnce(2, 10, () -> true);

        assertThat(r.failed()).isFalse();
        assertThat(r.deleted()).isEqualTo(4);
        List<Long> left = jdbcTemplate.queryForList("SELECT id FROM account_tokens ORDER BY id", Long.class);
        assertThat(left).containsExactlyInAnyOrder(usedExactlySevenDays, revokedRecent, usable)
                .doesNotContain(expiredOld, usedJustBefore, verificationRevokedOld, activeButExpiredLongAgo);
    }

    @Test
    void respectsTheBatchLimitAndTheTimeBudget() {
        for (int i = 0; i < 5; i++) {
            row("PASSWORD_RESET", "2026-12-01T00:00:00Z", "2026-12-01T00:15:00Z", null, "2026-12-01T00:01:00Z");
        }
        assertThat(job.runOnce(2, 1, () -> true).deleted()).isEqualTo(2);
        assertThat(job.runOnce(2, 10, () -> false).deleted()).isZero();
        assertThat(job.runOnce(2, 10, () -> true)).extracting(AccountTokenCleanupJob.RunResult::deleted,
                AccountTokenCleanupJob.RunResult::batches).containsExactly(3, 2);
    }

    @Test
    void recentIssueRecordsUsedForRateLimitsAreKept() {
        // 최근 1시간 발급 기록(폐기된 것 포함)은 남는다
        for (int i = 0; i < 3; i++) {
            row("EMAIL_VERIFICATION", "2026-12-19T23:30:0" + i + "Z", "2026-12-20T23:30:00Z", null,
                    "2026-12-19T23:40:0" + i + "Z");
        }
        assertThat(job.runOnce(100, 10, () -> true).deleted()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isEqualTo(3);
    }
}
