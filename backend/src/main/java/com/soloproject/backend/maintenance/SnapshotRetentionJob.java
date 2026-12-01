package com.soloproject.backend.maintenance;

import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.recovery.DeadEventRecoverySweep;
import com.soloproject.backend.user.UserRepository;

/**
 * 스냅샷 보존 (SPEC §4, P5 5-8 M12·N4). 기준은 실제 현재 날짜가 아니라 <b>사용자의 현재 프로필 대상 월</b>이다(과거 기준일 D1 데모 보호).
 * cutoff = 현재 대상 월 − 12개월, {@code target_month < cutoff}인 행만 지운다: 정확히 12개월 전 달은 남는다.
 * 그래서 과거·현재 월은 최대 13개(현재 포함)가 남고, 미래 대상 월(기준일을 과거로 옮긴 경우)은 지우지 않으므로 전체 행 수가
 * 항상 12개는 아니다. 현재·직전 월은 cutoff보다 늘 늦어 지워지지 않는다. 프로필이 없는 사용자는 지우지 않는다.
 * V4 이전 NULL 행도 같은 기준이다. 35일 폴백 유효기간과는 별개다.
 * <p>
 * 사용자별 짧은 트랜잭션: ① users {@code FOR SHARE} → ② 프로필 {@code FOR SHARE}(기준일을 잠근 뒤 다시 읽는다. 프로필 수정은
 * 기다린다) → ④ DELETE. FORECAST 저장(① users FOR SHARE → ② 프로필 FOR SHARE → ④ 현재 대상 월 upsert)과 순서가 같고
 * 지우는 달은 현재 대상 월이 아니다.
 */
@Component
public class SnapshotRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(SnapshotRetentionJob.class);
    public static final int KEEP_MONTHS = 12;

    /**
     * @param failed  사용자 단계가 예외로 롤백된 수 (전체 장애로 멈춘 사용자 제외)
     * @param aborted DB 전체 장애로 실행을 멈췄는가
     */
    public record RunResult(int users, int deleted, int failed, boolean aborted) {
    }

    /**
     * 후보 순환 (P5 최종 보완 A): 이 JVM이 마지막으로 본 user_id 뒤부터 keyset으로 읽고, 끝에 닿으면 앞에서부터 남은 몫을 채운다.
     * 계속 실패하는 사용자가 앞쪽에 상한만큼 있어도 다음 실행은 그 뒤를 본다. 위치는 메모리에만 있다(재시작하면 맨 앞부터).
     * 다른 인스턴스와 같은 사용자를 보더라도 지우는 조건이 같아 결과가 같다(멱등).
     */
    private final java.util.concurrent.atomic.AtomicLong after = new java.util.concurrent.atomic.AtomicLong();

    static final String CANDIDATES = """
            SELECT p.user_id FROM financial_profiles p
             WHERE EXISTS (SELECT 1 FROM monthly_pattern_snapshots s WHERE s.user_id = p.user_id
                            AND s.target_month < (date_trunc('month', p.balance_as_of) - interval '12 months')::date)
            """;

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final TransactionTemplate tx;

    public SnapshotRetentionJob(JdbcTemplate jdbc, UserRepository users, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.users = users;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** 현재 대상 월 기준 cutoff (이 달보다 이전만 지운다) */
    public static LocalDate cutoff(LocalDate balanceAsOf) {
        return YearMonth.from(balanceAsOf).minusMonths(KEEP_MONTHS).atDay(1);
    }

    List<Long> candidates(int userLimit) {
        long from = after.get();
        List<Long> ids = new java.util.ArrayList<>(jdbc.queryForList(CANDIDATES
                + " AND p.user_id > ? ORDER BY p.user_id LIMIT ?", Long.class, from, userLimit));
        if (ids.size() < userLimit && from > 0) {
            ids.addAll(jdbc.queryForList(CANDIDATES + " AND p.user_id <= ? ORDER BY p.user_id LIMIT ?", Long.class, from,
                    userLimit - ids.size()));
        }
        return ids;
    }

    public RunResult runOnce(int userLimit, BooleanSupplier timeLeft) {
        List<Long> candidates = candidates(userLimit);
        if (candidates.isEmpty()) {
            after.set(0);
        }
        int done = 0;
        int deleted = 0;
        int failed = 0;
        boolean aborted = false;
        for (long userId : candidates) {
            if (!timeLeft.getAsBoolean()) {
                break;
            }
            try {
                Integer n = tx.execute(s -> {
                    users.lockForShare(userId).orElseThrow();                                                  // ①
                    LocalDate asOf = jdbc.query("SELECT balance_as_of FROM financial_profiles WHERE user_id = ? FOR SHARE",
                            (rs, i) -> rs.getObject(1, LocalDate.class), userId).stream().findFirst().orElse(null);   // ②
                    if (asOf == null) {
                        return 0;
                    }
                    return jdbc.update("DELETE FROM monthly_pattern_snapshots WHERE user_id = ? AND target_month < ?",
                            userId, Date.valueOf(cutoff(asOf)));                                                    // ④
                });
                done++;
                deleted += n == null ? 0 : n;
            } catch (RuntimeException e) {
                DeadEventRecoverySweep.FailureKind kind = DeadEventRecoverySweep.failureKind(e);
                if (kind == DeadEventRecoverySweep.FailureKind.GLOBAL) {
                    log.error("snapshot retention stopped by database failure user={} type={} sqlState={}", userId,
                            e.getClass().getSimpleName(), DeadEventRecoverySweep.sqlState(e));
                    aborted = true;
                    break;
                }
                failed++;
                if (kind == DeadEventRecoverySweep.FailureKind.CONCURRENT) {
                    log.warn("snapshot retention user skipped by concurrent change user={} type={} sqlState={}", userId,
                            e.getClass().getSimpleName(), DeadEventRecoverySweep.sqlState(e));
                } else {
                    log.error("snapshot retention user step failed user={} type={} sqlState={}", userId,
                            e.getClass().getSimpleName(), DeadEventRecoverySweep.sqlState(e));
                }
            }
            after.set(userId);   // 다음 실행은 이 뒤부터 (실패한 사용자도 지나간다)
        }
        log.info("snapshot retention users={} deleted={} failed={} aborted={}", done, deleted, failed, aborted);
        return new RunResult(done, deleted, failed, aborted);
    }
}
