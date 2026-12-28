package com.soloproject.backend.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.user.User;
import com.soloproject.backend.user.UserRepository;

/**
 * 비밀번호 재설정의 짧은 트랜잭션들 (PX X4, SPEC §10.2·§10.4 R11·R13·S7, AGENTS §2 PX 계정 트랜잭션). {@link PasswordResetService}와 다른
 * 빈으로 두어 self-invocation 없이 트랜잭션 프록시를 거친다. BCrypt는 호출자가 트랜잭션 밖에서 끝낸다. 잠금 순서는 users → account_tokens이고
 * 토큰 행을 먼저 잠그지 않는다. 55P03은 바깥의 {@link AccountLockTimeout#run}이, 40P01은 기존 DeadlockRetry가 처리한다(새 트랜잭션 1회).
 * ledger_version·analysis_version·금융 데이터·Outbox는 건드리지 않는다.
 */
@Service
public class PasswordResetWriter {

    /** 계정별 재설정 토큰 발급 한도: 최근 1시간 3건 (SPEC §10.3, 사용·폐기된 토큰 포함) */
    static final int ACCOUNT_ISSUE_LIMIT = 3;
    static final Duration ACCOUNT_ISSUE_WINDOW = Duration.ofHours(1);

    private static final AccountTokenPurpose PURPOSE = AccountTokenPurpose.PASSWORD_RESET;

    private final UserRepository users;
    private final AccountTokenService accountTokens;
    private final AccountLockTimeout lockTimeout;
    private final AccountMailDispatcher mailDispatcher;
    private final PasswordResetMails mails;
    private final Clock clock;

    public PasswordResetWriter(UserRepository users, AccountTokenService accountTokens, AccountLockTimeout lockTimeout,
                               AccountMailDispatcher mailDispatcher, PasswordResetMails mails, Clock clock) {
        this.users = users;
        this.accountTokens = accountTokens;
        this.lockTimeout = lockTimeout;
        this.mailDispatcher = mailDispatcher;
        this.mails = mails;
        this.clock = clock;
    }

    /**
     * 재설정 요청 (토큰 발급). 결과를 돌려주지 않는다(호출자는 항상 같은 202).
     * <ol>
     *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장, SPEC §10.8)</li>
     *   <li>이메일 조회(잠금 없음, 로그인과 같은 대소문자 무시). 없으면 아무것도 쓰지 않고 끝낸다</li>
     *   <li>① users {@code FOR NO KEY UPDATE}. 그 사이 사용자가 없어졌으면 끝낸다</li>
     *   <li>같은 잠금 아래에서 최근 1시간 발급 건수 확인. 3건 이상이면 기존 토큰을 바꾸지 않고 끝낸다</li>
     *   <li>④ 기존 활성 재설정 토큰 폐기 + 새 토큰 INSERT ({@link AccountTokenService#issue})</li>
     *   <li>재설정 메일을 커밋 후 발송으로 등록 (롤백되면 보내지 않음)</li>
     * </ol>
     */
    @Transactional
    public void issue(String email) {
        lockTimeout.apply();
        Optional<User> found = users.findByEmailIgnoringCase(email);
        if (found.isEmpty()) {
            return;
        }
        long userId = found.get().getId();
        if (users.lockForAccountUpdate(userId).isEmpty()) {
            return;
        }
        if (accountTokens.countIssuedWithin(userId, PURPOSE, ACCOUNT_ISSUE_WINDOW) >= ACCOUNT_ISSUE_LIMIT) {
            return;   // 계정 한도 초과: 발급·폐기·메일 없음, 응답은 같은 202
        }
        IssuedAccountToken token = accountTokens.issue(userId, PURPOSE);
        mailDispatcher.sendAfterCommit(mails.resetLink(found.get().getEmail(), token));
    }

    /**
     * 확인 전 사전 조회 (짧은 읽기 트랜잭션, 잠금 없음). BCrypt 비용을 쓸 가치가 있는 후보인지, 링크 확인에서는 지금 쓸 수 있는지만 본다. 이 결과로 소비·갱신하지 않는다.
     */
    @Transactional(readOnly = true)
    public boolean hasCandidate(String rawToken) {
        return accountTokens.findCandidateUserId(rawToken, PURPOSE).isPresent();
    }

    /**
     * 재설정 확인. 어느 단계가 실패해도 전체가 롤백된다(토큰도 소비되지 않은 상태로 돌아간다).
     * <ol>
     *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장)</li>
     *   <li>토큰 후보 다시 조회(잠금 없음). 없으면 INVALID_TOKEN</li>
     *   <li>① users {@code FOR NO KEY UPDATE}. 없으면 INVALID_TOKEN</li>
     *   <li>④ 조건부 소비(해시·목적·사용자·미사용·미폐기·{@code expires_at > now}). 0건이면 INVALID_TOKEN</li>
     *   <li>새 해시·{@code token_version + 1}·이메일 인증 시각(NULL일 때만)을 한 문장으로. 정확히 1행이 아니면 오류</li>
     *   <li>④ 같은 사용자의 다른 미사용 재설정 토큰 폐기 (이메일 인증 토큰은 그대로)</li>
     *   <li>성공 안내 메일을 커밋 후 발송으로 등록</li>
     * </ol>
     */
    @Transactional
    public void confirm(String rawToken, String newHash) {
        lockTimeout.apply();
        long userId = accountTokens.findCandidateUserId(rawToken, PURPOSE).orElseThrow(PasswordResetWriter::invalidToken);
        users.lockForAccountUpdate(userId).orElseThrow(PasswordResetWriter::invalidToken);
        accountTokens.consume(userId, rawToken, PURPOSE).orElseThrow(PasswordResetWriter::invalidToken);
        int updated = users.resetPassword(userId, newHash, now());
        if (updated != 1) {
            throw new IllegalStateException("password reset affected unexpected rows");
        }
        accountTokens.revokeUnused(userId, PURPOSE);
        String email = users.findEmail(userId)
                .orElseThrow(() -> new IllegalStateException("locked user has no email"));
        mailDispatcher.sendAfterCommit(mails.resetSuccessNotice(email));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException invalidToken() {
        return new ApiException(ErrorCode.INVALID_TOKEN);
    }
}
