package com.soloproject.backend.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.user.UserRepository;

/**
 * PX X2 계정 토큰 발급·소비 (SPEC §10.2, AGENTS §2 PX 계정 트랜잭션·§9.5 토큰). 호출자 계정 트랜잭션의 순서
 * ({@code SET LOCAL lock_timeout} → 잠그지 않는 후보 조회 → users {@code FOR NO KEY UPDATE} → 토큰 변경 → 업무 변경 → 커밋)를
 * 테스트가 그대로 따른다. 시각은 {@link MutableClock}(앱 Clock)이며 DB 시각을 쓰지 않는다.
 */
@Import(MutableClock.Config.class)
class AccountTokenServiceIntegrationTest extends PostgresIntegrationTest {

    @Autowired private AccountTokenService service;
    @Autowired private AccountLockTimeout lockTimeout;
    @Autowired private UserRepository users;
    @Autowired private MutableClock clock;
    @Autowired private PlatformTransactionManager txManager;

    private TransactionTemplate tx;
    private long userId;
    private Instant t0;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        t0 = Instant.parse("2026-12-10T01:00:00Z");
        clock.set(t0);
        userId = newUser("token@example.com");
    }

    private long newUser(String email) {
        return jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) VALUES (?, '$2a$10$x', "
                + "'ROLE_USER') RETURNING id", Long.class, email);
    }

    /** 호출자 계정 트랜잭션의 발급 순서 */
    private IssuedAccountToken issue(long user, AccountTokenPurpose purpose) {
        return tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(user).orElseThrow();
            return service.issue(user, purpose);
        });
    }

    /** 호출자 계정 트랜잭션의 소비 순서: 후보 조회(잠금 없음) → users 잠금 → 조건부 소비 */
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

    private Map<String, Object> row(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM account_tokens WHERE id = ?", id);
    }

    @Test
    void issueStoresOnlyTheHashWithClockBasedTimes() {
        IssuedAccountToken t = issue(userId, AccountTokenPurpose.PASSWORD_RESET);

        Map<String, Object> r = row(t.id());
        assertThat(r.get("token_hash")).isEqualTo(AccountTokenCodec.hash(t.rawToken()));
        assertThat(((java.sql.Timestamp) r.get("created_at")).toInstant()).isEqualTo(t0);
        assertThat(((java.sql.Timestamp) r.get("expires_at")).toInstant()).isEqualTo(t0.plus(Duration.ofMinutes(15)));
        assertThat(r.get("used_at")).isNull();
        assertThat(r.get("revoked_at")).isNull();
        // 원문은 DB 어디에도 없다
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM account_tokens t WHERE position(? in t::text) > 0", Integer.class, t.rawToken()))
                .isZero();
    }

    @Test
    void tokenIsValidUntilJustBeforeExpiresAtAndExpiredFromExactlyExpiresAt() {
        IssuedAccountToken a = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        clock.set(a.expiresAt());
        assertThat(consume(a.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).as("expires_at과 같은 시각부터 만료").isEmpty();

        IssuedAccountToken b = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        clock.set(b.expiresAt().minus(1, ChronoUnit.MICROS));
        assertThat(consume(b.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).contains(b.id());
        assertThat(((java.sql.Timestamp) row(b.id()).get("used_at")).toInstant())
                .isEqualTo(b.expiresAt().minus(1, ChronoUnit.MICROS));
    }

    @Test
    void emailVerificationTokenLasts24Hours() {
        IssuedAccountToken t = issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        assertThat(t.expiresAt()).isEqualTo(t0.plus(Duration.ofHours(24)));
        clock.set(t0.plus(Duration.ofHours(24)).minusSeconds(1));
        assertThat(consume(t.rawToken(), AccountTokenPurpose.EMAIL_VERIFICATION)).contains(t.id());
    }

    @Test
    void usedRevokedForgedAndOtherPurposeTokensAllFailTheSameWay() {
        IssuedAccountToken reset = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        IssuedAccountToken verify = issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);

        // 목적 혼용: 인증 토큰으로 재설정, 재설정 토큰으로 인증
        assertThat(consume(verify.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        assertThat(consume(reset.rawToken(), AccountTokenPurpose.EMAIL_VERIFICATION)).isEmpty();
        // 위조
        assertThat(consume(new AccountTokenCodec().newRawToken(), AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        assertThat(consume("not-a-token", AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        // 정상 1회, 재사용 실패
        assertThat(consume(reset.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).contains(reset.id());
        assertThat(consume(reset.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        // 재발급으로 폐기된 이전 토큰
        IssuedAccountToken first = issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        assertThat(row(verify.id()).get("revoked_at")).isNotNull();
        IssuedAccountToken second = issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        assertThat(row(first.id()).get("revoked_at")).isNotNull();
        assertThat(consume(first.rawToken(), AccountTokenPurpose.EMAIL_VERIFICATION)).isEmpty();
        assertThat(consume(second.rawToken(), AccountTokenPurpose.EMAIL_VERIFICATION)).contains(second.id());
    }

    @Test
    void reissueAlsoRevokesAnExpiredButUnusedToken() {
        IssuedAccountToken old = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        clock.set(t0.plus(Duration.ofHours(2)));
        IssuedAccountToken fresh = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        assertThat(((java.sql.Timestamp) row(old.id()).get("revoked_at")).toInstant()).isEqualTo(t0.plus(Duration.ofHours(2)));
        assertThat(row(fresh.id()).get("revoked_at")).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE used_at IS NULL "
                + "AND revoked_at IS NULL", Integer.class)).isEqualTo(1);
    }

    @Test
    void consumingAnotherUsersTokenWithTheWrongLockedUserFails() {
        long other = newUser("other@example.com");
        IssuedAccountToken t = issue(other, AccountTokenPurpose.PASSWORD_RESET);
        Optional<Long> r = tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(userId).orElseThrow();
            return service.consume(userId, t.rawToken(), AccountTokenPurpose.PASSWORD_RESET);
        });
        assertThat(r).isEmpty();
        assertThat(row(t.id()).get("used_at")).isNull();
    }

    @Test
    void whenTheCallersBusinessStepFailsAfterConsumingTheConsumptionIsRolledBack() {
        IssuedAccountToken t = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        assertThatThrownBy(() -> tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(userId).orElseThrow();
            assertThat(service.consume(userId, t.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).contains(t.id());
            throw new IllegalStateException("business step failed");   // 예: 비밀번호 변경 실패
        })).hasMessage("business step failed");

        assertThat(row(t.id()).get("used_at")).isNull();
        assertThat(consume(t.rawToken(), AccountTokenPurpose.PASSWORD_RESET)).contains(t.id());
    }

    @Test
    void whenTheIssuingTransactionRollsBackNoTokenRemainsAndThePreviousOneIsNotRevoked() {
        IssuedAccountToken before = issue(userId, AccountTokenPurpose.PASSWORD_RESET);
        assertThatThrownBy(() -> tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(userId).orElseThrow();
            service.issue(userId, AccountTokenPurpose.PASSWORD_RESET);
            throw new IllegalStateException("rollback");
        })).hasMessage("rollback");
        List<Long> ids = jdbcTemplate.queryForList("SELECT id FROM account_tokens", Long.class);
        assertThat(ids).containsExactly(before.id());
        assertThat(row(before.id()).get("revoked_at")).isNull();
    }

    @Test
    void callsWithoutAnOpenTransactionAreRefusedThroughTheProxy() {
        assertThatThrownBy(() -> service.issue(userId, AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> service.consume(userId, "x", AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> service.findCandidateUserId("x", AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isZero();
    }

    @Test
    void dbBasedIssueCountsForLaterRateLimits() {
        issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        clock.set(t0.plusSeconds(61));
        issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        clock.set(t0.plusSeconds(3600));
        issue(userId, AccountTokenPurpose.EMAIL_VERIFICATION);
        AccountTokenRepository repo = new AccountTokenRepository(jdbcTemplate);
        // created_at > after (경계 제외): 정확히 1시간 전 발급은 세지 않는다
        assertThat(repo.countCreatedAfter(userId, AccountTokenPurpose.EMAIL_VERIFICATION, t0)).isEqualTo(2);
        assertThat(repo.countCreatedAfter(userId, AccountTokenPurpose.EMAIL_VERIFICATION, t0.minusSeconds(1)))
                .isEqualTo(3);
        assertThat(repo.countCreatedAfter(userId, AccountTokenPurpose.PASSWORD_RESET, t0.minusSeconds(1))).isZero();
        assertThat(repo.createdAtAfter(userId, AccountTokenPurpose.EMAIL_VERIFICATION, t0.minusSeconds(1)))
                .containsExactly(t0.plusSeconds(3600), t0.plusSeconds(61), t0);
    }
}
