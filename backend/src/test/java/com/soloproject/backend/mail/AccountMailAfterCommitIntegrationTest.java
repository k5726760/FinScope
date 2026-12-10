package com.soloproject.backend.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.support.MutableClock;
import com.soloproject.backend.support.PostgresIntegrationTest;
import com.soloproject.backend.user.UserRepository;

/**
 * PX X2 커밋 후 발송 (SPEC §10.2 D3·Q1, AGENTS §9.5 "커밋 후에만 발송, 롤백되면 발송 없음"). 실제 SMTP 대신 테스트 캡처 구현만 쓴다.
 * 링크는 설정된 기준 주소 + 프래그먼트이며, DB에는 원문 토큰이 남지 않는다.
 */
@Import(MutableClock.Config.class)
class AccountMailAfterCommitIntegrationTest extends PostgresIntegrationTest {

    @Autowired private AccountMailDispatcher dispatcher;
    @Autowired private AccountMailProperties mailProperties;
    @Autowired private AccountTokenService tokens;
    @Autowired private AccountLockTimeout lockTimeout;
    @Autowired private UserRepository users;
    @Autowired private MutableClock clock;
    @Autowired private PlatformTransactionManager txManager;

    private TransactionTemplate tx;
    private long userId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        clock.set(Instant.parse("2026-12-10T03:00:00Z"));
        userId = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) VALUES "
                + "('mail@example.com', '$2a$10$x', 'ROLE_USER') RETURNING id", Long.class);
    }

    private IssuedAccountToken issueAndQueueMail(boolean failAfter) {
        return tx.execute(s -> {
            lockTimeout.apply();
            users.lockForAccountUpdate(userId).orElseThrow();
            IssuedAccountToken t = tokens.issue(userId, AccountTokenPurpose.PASSWORD_RESET);
            String link = mailProperties.frontend().link(t.purpose(), t.rawToken());
            dispatcher.sendAfterCommit(new AccountMail("mail@example.com", "비밀번호 재설정", "링크: " + link,
                    t.purpose().name(), t.id()));
            assertThat(capturedMail.sent()).as("커밋 전에는 보내지 않는다").isEmpty();
            if (failAfter) {
                throw new IllegalStateException("rollback");
            }
            return t;
        });
    }

    @Test
    void committedTransactionSendsOneMailWithAFragmentLinkAndNoRawTokenInTheDatabase() throws Exception {
        capturedMail.expect(1);
        IssuedAccountToken t = issueAndQueueMail(false);
        assertThat(capturedMail.awaitDelivered(10)).isTrue();

        assertThat(capturedMail.sent()).singleElement().satisfies(m -> {
            assertThat(m.to()).isEqualTo("mail@example.com");
            assertThat(m.body()).contains(TEST_CORS_ORIGIN + "/password-reset#token=" + t.rawToken());
            assertThat(m.tokenId()).isEqualTo(t.id());
        });
        assertThat(jdbcTemplate.queryForObject("SELECT token_hash FROM account_tokens WHERE id = ?", String.class,
                t.id())).isEqualTo(AccountTokenCodec.hash(t.rawToken()));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens a WHERE position(? in a::text) > 0",
                Integer.class, t.rawToken())).isZero();
    }

    @Test
    void rolledBackTransactionSendsNothingAndLeavesNoToken() throws Exception {
        capturedMail.expect(1);
        assertThatThrownBy(() -> issueAndQueueMail(true)).hasMessage("rollback");
        assertThat(capturedMail.awaitDelivered(1)).isFalse();
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens", Integer.class)).isZero();
    }

    @Test
    void sendFailureAfterCommitKeepsTheTokenUsableAndDoesNotRetry() throws Exception {
        capturedMail.behavior(m -> {
            throw new org.springframework.mail.MailSendException("down");
        });
        IssuedAccountToken t = issueAndQueueMail(false);   // 커밋·응답은 실패와 무관
        Thread.sleep(300);
        assertThat(capturedMail.sent()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM account_tokens WHERE id = ? AND used_at IS NULL "
                + "AND revoked_at IS NULL", Integer.class, t.id())).isEqualTo(1);
    }

    @Test
    void registeringOutsideATransactionIsRefused() {
        assertThatThrownBy(() -> dispatcher.sendAfterCommit(
                new AccountMail("mail@example.com", "s", "b", "PASSWORD_RESET", 1L)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(capturedMail.sent()).isEmpty();
    }
}
