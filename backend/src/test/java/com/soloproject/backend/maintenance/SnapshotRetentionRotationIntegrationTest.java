package com.soloproject.backend.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import com.soloproject.backend.user.UserRepository;

/**
 * P5 최종 보완 A (2026-12-01 사용자 승인): 스냅샷 정리의 반복 실패 후보 기아 방지와 DB 전체 장애 시 중단.
 * <b>예방적 장애 주입 검증이다</b>: 정상 흐름에서 같은 사용자가 계속 실패하는 경로는 관측되지 않았다. 반복 실패는 실제 DELETE를
 * 실행한 <b>뒤</b> 예외를 던지는 JdbcTemplate로 만들고(실제 롤백 확인), 전체 장애는 PostgreSQL을 멈추지 않고 트랜잭션 시작 실패를
 * 주입한다. 보존 기준(12개월 전 달·직전·현재·미래 보존, 프로필 없는 사용자 제외)은 기존 {@code CleanupJobsIntegrationTest}가 본다.
 */
class SnapshotRetentionRotationIntegrationTest extends MaintenanceTestSupport {

    @Autowired private UserRepository users;

    private final Set<Long> poisoned = ConcurrentHashMap.newKeySet();

    private JdbcTemplate poisonJdbc() {
        return new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                int n = super.update(sql, args);
                if (sql.startsWith("DELETE FROM monthly_pattern_snapshots") && poisoned.contains((Long) args[0])) {
                    throw new DataIntegrityViolationException("injected after delete");
                }
                return n;
            }
        };
    }

    private List<String> months(long u) {
        return jdbcTemplate.queryForList("SELECT to_char(target_month, 'YYYY-MM') FROM monthly_pattern_snapshots "
                + "WHERE user_id = ? ORDER BY target_month", String.class, u);
    }

    /** 프로필 2019-10 + 오래된 달 2018-01, 직전·현재 달 */
    private long userWithSnapshots(String email) {
        long u = user(email);
        profile(u, "2019-10-15");
        for (String m : List.of("2018-01", "2019-09", "2019-10")) {
            snapshot(u, m, m + "-05", T0);
        }
        return u;
    }

    @Test
    void repeatedlyFailingUsersAtTheFrontDoNotStarveLaterUsersAndTheirDeletesRollBack() {
        long p1 = userWithSnapshots("sp1@example.com");
        long p2 = userWithSnapshots("sp2@example.com");
        long n1 = userWithSnapshots("sn1@example.com");
        long noProfile = user("snp@example.com");
        snapshot(noProfile, "2010-01", "2010-01-05", T0);
        poisoned.addAll(List.of(p1, p2));

        // 순환 없는 동작(재시작 직후와 같다): 새 인스턴스는 앞의 두 사용자만 보고 둘 다 실패한다
        SnapshotRetentionJob.RunResult fresh = new SnapshotRetentionJob(poisonJdbc(), users, transactionManager)
                .runOnce(2, () -> true);
        assertThat(fresh.failed()).isEqualTo(2);
        assertThat(fresh.users()).isZero();
        assertThat(months(p1)).as("DELETE rolled back").containsExactly("2018-01", "2019-09", "2019-10");
        assertThat(months(n1)).containsExactly("2018-01", "2019-09", "2019-10");

        SnapshotRetentionJob job = new SnapshotRetentionJob(poisonJdbc(), users, transactionManager);
        assertThat(job.runOnce(2, () -> true).failed()).isEqualTo(2);
        SnapshotRetentionJob.RunResult r2 = job.runOnce(2, () -> true);           // 그 뒤부터: n1, 다시 앞의 p1
        assertThat(r2.users()).isOne();
        assertThat(r2.deleted()).isOne();
        assertThat(r2.failed()).isOne();
        assertThat(months(n1)).containsExactly("2019-09", "2019-10");             // 직전·현재 달은 남는다
        assertThat(months(p1)).containsExactly("2018-01", "2019-09", "2019-10");
        assertThat(months(noProfile)).containsExactly("2010-01");
        poisoned.clear();
        SnapshotRetentionJob.RunResult r3 = job.runOnce(2, () -> true);
        assertThat(r3.deleted()).isEqualTo(2);
        assertThat(months(p1)).containsExactly("2019-09", "2019-10");
        assertThat(months(p2)).containsExactly("2019-09", "2019-10");
        assertThat(job.runOnce(2, () -> true).users()).isZero();                  // 더 지울 후보 없음
        assertThat(months(noProfile)).containsExactly("2010-01");
    }

    @Test
    void aDatabaseOutageStopsTheRunWithoutTryingTheRemainingUsers() {
        long a = userWithSnapshots("so1@example.com");
        long b = userWithSnapshots("so2@example.com");
        long c = userWithSnapshots("so3@example.com");
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        PlatformTransactionManager failing = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                if (calls.incrementAndGet() > 1) {
                    refused.incrementAndGet();
                    throw new CannotCreateTransactionException("injected",
                            new SQLTransientConnectionException("injected", "08001"));
                }
                return transactionManager.getTransaction(definition);
            }

            @Override
            public void commit(TransactionStatus status) {
                transactionManager.commit(status);
            }

            @Override
            public void rollback(TransactionStatus status) {
                transactionManager.rollback(status);
            }
        };
        SnapshotRetentionJob.RunResult r = new SnapshotRetentionJob(jdbcTemplate, users, failing).runOnce(1000, () -> true);
        assertThat(r.aborted()).isTrue();
        assertThat(r.users()).isOne();
        assertThat(r.failed()).isZero();
        assertThat(refused.get()).as("no further user after the outage").isOne();
        assertThat(months(a)).containsExactly("2019-09", "2019-10");
        assertThat(months(b)).containsExactly("2018-01", "2019-09", "2019-10");
        assertThat(months(c)).containsExactly("2018-01", "2019-09", "2019-10");
    }
}
