package com.soloproject.backend.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.user.UserRepository;

/**
 * PX X2 토큰 동시성 (AGENTS §9.5 "동시 confirm 2건 중 1건 성공", §8 "@Transactional 롤백 방식 금지"). 각 작업은 자기 트랜잭션을 커밋한다.
 * 시작은 {@link CyclicBarrier}로 맞춘다. 같은 토큰을 동시에 소비하면 users 잠금으로 줄을 서고, 뒤의 조건부 UPDATE는 0건이 된다.
 */
@Import(MutableClock.Config.class)
class AccountTokenConcurrencyIntegrationTest extends PostgresIntegrationTest {

    @Autowired private AccountTokenService service;
    @Autowired private AccountLockTimeout lockTimeout;
    @Autowired private UserRepository users;
    @Autowired private MutableClock clock;
    @Autowired private PlatformTransactionManager txManager;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private TransactionTemplate tx;
    private long userId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        clock.set(Instant.parse("2026-12-10T02:00:00Z"));
        userId = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) VALUES "
                + "('race@example.com', '$2a$10$x', 'ROLE_USER') RETURNING id", Long.class);
    }

    @AfterEach
    void stop() throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private IssuedAccountToken issue(AccountTokenPurpose purpose) {
        return tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(userId).orElseThrow();
            return service.issue(userId, purpose);
        });
    }

    private Optional<Long> consume(String raw, AccountTokenPurpose purpose) {
        return tx.execute(s -> {
            lockTimeout.apply();
            Optional<Long> candidate = service.findCandidateUserId(raw, purpose);
            if (candidate.isEmpty()) {
                return Optional.<Long>empty();
            }
            users.lockForAccountUpdate(candidate.get()).orElseThrow();
            return service.consume(candidate.get(), raw, purpose);
        });
    }

    @Test
    void twoConcurrentConfirmationsOfOneTokenSucceedExactlyOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            IssuedAccountToken t = issue(AccountTokenPurpose.PASSWORD_RESET);
            CyclicBarrier start = new CyclicBarrier(2);
            List<Future<Optional<Long>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return consume(t.rawToken(), AccountTokenPurpose.PASSWORD_RESET);
                }));
            }
            int success = 0;
            for (Future<Optional<Long>> f : futures) {
                if (f.get(30, TimeUnit.SECONDS).isPresent()) {
                    success++;
                }
            }
            assertThat(success).as("round " + round).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE id = ? "
                    + "AND used_at IS NOT NULL", Integer.class, t.id())).isEqualTo(1);
        }
    }

    @Test
    void concurrentIssuesForOneUserAndPurposeLeaveExactlyOneActiveToken() throws Exception {
        CyclicBarrier start = new CyclicBarrier(6);
        List<Future<IssuedAccountToken>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return issue(AccountTokenPurpose.EMAIL_VERIFICATION);
            }));
        }
        List<IssuedAccountToken> issued = new ArrayList<>();
        for (Future<IssuedAccountToken> f : futures) {
            issued.add(f.get(30, TimeUnit.SECONDS));   // users 잠금으로 순서대로 처리되어 부분 UNIQUE 충돌이 없다
        }
        assertThat(issued).hasSize(6);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE used_at IS NULL "
                + "AND revoked_at IS NULL", Integer.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE revoked_at IS NOT NULL",
                Integer.class)).isEqualTo(5);
        long usable = issued.stream().filter(t -> consume(t.rawToken(), AccountTokenPurpose.EMAIL_VERIFICATION)
                .isPresent()).count();
        assertThat(usable).isEqualTo(1);
    }

    @Test
    void reissueRacingWithConfirmationNeverLeavesTwoUsableTokens() throws Exception {
        for (int round = 0; round < 10; round++) {
            IssuedAccountToken old = issue(AccountTokenPurpose.PASSWORD_RESET);
            CyclicBarrier start = new CyclicBarrier(2);
            Future<Optional<Long>> confirm = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return consume(old.rawToken(), AccountTokenPurpose.PASSWORD_RESET);
            });
            Future<IssuedAccountToken> reissue = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return issue(AccountTokenPurpose.PASSWORD_RESET);
            });
            confirm.get(30, TimeUnit.SECONDS);
            IssuedAccountToken fresh = reissue.get(30, TimeUnit.SECONDS);
            // 어느 쪽이 먼저든 이전 토큰은 끝났고(사용 또는 폐기), 쓸 수 있는 것은 새 토큰 하나다
            assertThat(jdbcTemplate.queryForObject("SELECT num_nonnulls(used_at, revoked_at) FROM account_tokens "
                    + "WHERE id = ?", Integer.class, old.id())).isEqualTo(1);
            assertThat(consume(old.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
            assertThat(consume(fresh.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).contains(fresh.id());
        }
    }
}
