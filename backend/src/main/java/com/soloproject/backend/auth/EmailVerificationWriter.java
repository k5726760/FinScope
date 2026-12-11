package com.soloproject.backend.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.user.AuthUserState;
import com.soloproject.backend.user.UserRepository;

/**
 * 이메일 인증의 짧은 트랜잭션들 (PX X5, SPEC §10.2·§10.3·§10.4 R12, AGENTS §2 PX 계정 트랜잭션). {@link EmailVerificationService}와 다른
 * 빈으로 두어 self-invocation 없이 트랜잭션 프록시를 거친다. 잠금 순서는 users → account_tokens이고 토큰 행을 먼저 잠그지 않는다.
 * 55P03은 바깥의 {@link AccountLockTimeout#run}이, 40P01은 기존 DeadlockRetry가 처리한다(새 트랜잭션 1회).
 * {@code token_version}·ledger_version·analysis_version·금융 데이터·Outbox와 비밀번호 재설정 토큰은 건드리지 않는다.
 */
@Service
public class EmailVerificationWriter {

    /** 사용자별 인증 메일 발급 최소 간격 60초 (SPEC §10.3, {@code account_tokens} 생성 시각 기준) */
    static final Duration ISSUE_INTERVAL = Duration.ofSeconds(60);
    /** 사용자별 최근 1시간 발급 한도 3건 (SPEC §10.3, 회원가입 최초 발급·사용·폐기·만료된 토큰 포함) */
    static final int HOURLY_ISSUE_LIMIT = 3;
    static final Duration HOURLY_WINDOW = Duration.ofHours(1);

    private static final AccountTokenPurpose PURPOSE = AccountTokenPurpose.EMAIL_VERIFICATION;

    private final UserRepository users;
    private final AccountTokenService accountTokens;
    private final AccountTokenRepository tokenRows;
    private final AccountLockTimeout lockTimeout;
    private final AccountMailDispatcher mailDispatcher;
    private final EmailVerificationMails mails;
    private final Clock clock;

    public EmailVerificationWriter(UserRepository users, AccountTokenService accountTokens, AccountTokenRepository tokenRows,
                                   AccountLockTimeout lockTimeout, AccountMailDispatcher mailDispatcher, EmailVerificationMails mails,
                                   Clock clock) {
        this.users = users;
        this.accountTokens = accountTokens;
        this.tokenRows = tokenRows;
        this.lockTimeout = lockTimeout;
        this.mailDispatcher = mailDispatcher;
        this.mails = mails;
        this.clock = clock;
    }

    /** 재요청 결과. {@code LIMITED}일 때만 {@code limit}·{@code retryAfterSeconds}가 의미 있다 */
    public record ResendResult(Status status, LimitKind limit, long retryAfterSeconds) {
        public enum Status { ISSUED, ALREADY_VERIFIED, LIMITED }

        static final ResendResult ISSUED = new ResendResult(Status.ISSUED, null, 0);
        static final ResendResult ALREADY_VERIFIED = new ResendResult(Status.ALREADY_VERIFIED, null, 0);
    }

    /** 사용자별 발급 제한 종류. 두 제한에 함께 걸리면 {@link #HOURLY}다(2026-12-11 사용자 확정 안내 우선순위) */
    public enum LimitKind { INTERVAL, HOURLY }

    /** 사용자별 발급 제한 판정 결과. {@code limit}이 null이면 허용 */
    record LimitDecision(LimitKind limit, long retryAfterSeconds) {
        static final LimitDecision ALLOWED = new LimitDecision(null, 0);

        boolean allowed() {
            return limit == null;
        }
    }

    /**
     * 회원가입 최초 인증 토큰 (결정 5·6). 회원가입 트랜잭션 안에서만 부른다({@link Propagation#MANDATORY}). 방금 INSERT한 자기 행을
     * {@code FOR NO KEY UPDATE}로 잠근다: 그 행은 이 트랜잭션이 만든 것이라 다른 트랜잭션은 커밋 전까지 보지도 잠그지도 못하므로 기다리지 않는다.
     * 그래서 회원가입에는 lock_timeout을 새로 두지 않는다. 발급 실패는 회원가입 전체 롤백(공통 500)이고, 메일은 커밋 후에만 등록된다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void issueAtSignup(long userId, String email) {
        users.lockForAccountUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("signed-up user row not found in its own transaction"));
        IssuedAccountToken token = accountTokens.issue(userId, PURPOSE);
        mailDispatcher.sendAfterCommit(mails.verificationLink(email, token));
    }

    /**
     * 인증 메일 재요청 (결정 1·3, SPEC §10.4).
     * <ol>
     *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장, SPEC §10.8)</li>
     *   <li>① users {@code FOR NO KEY UPDATE}. 그 사이 사용자가 없어졌으면 401 (인증 조회와 같은 판정)</li>
     *   <li>잠금 아래에서 인증 상태 확인. 이미 인증됐으면 토큰·메일·DB 한도 확인 없이 끝낸다(204)</li>
     *   <li>같은 잠금·같은 기준 시각으로 사용자별 발급 제한(60초 간격·최근 1시간 3건) 확인. 넘으면 기존 토큰을 바꾸지 않고 끝낸다(429)</li>
     *   <li>④ 기존 활성 인증 토큰 폐기 + 새 토큰 INSERT ({@link AccountTokenService#issue})</li>
     *   <li>인증 메일을 커밋 후 발송으로 등록 (롤백되면 보내지 않음)</li>
     * </ol>
     */
    @Transactional
    public ResendResult resend(long userId) {
        lockTimeout.apply();
        users.lockForAccountUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        AuthUserState state = users.findAuthState(userId)
                .orElseThrow(() -> new IllegalStateException("locked user has no auth state"));
        if (state.emailVerified()) {
            return ResendResult.ALREADY_VERIFIED;
        }
        Instant now = now();
        LimitDecision decision = evaluate(tokenRows.createdAtAfter(userId, PURPOSE, now.minus(HOURLY_WINDOW)), now);
        if (!decision.allowed()) {
            return new ResendResult(ResendResult.Status.LIMITED, decision.limit(), decision.retryAfterSeconds());
        }
        String email = users.findEmail(userId).orElseThrow(() -> new IllegalStateException("locked user has no email"));
        IssuedAccountToken token = accountTokens.issue(userId, PURPOSE);
        mailDispatcher.sendAfterCommit(mails.verificationLink(email, token));
        return ResendResult.ISSUED;
    }

    /**
     * 사용자별 발급 제한 (SPEC §10.3, 결정 3). {@code recentDesc}는 {@code created_at > now − 1h}인 발급 시각(최근 순)이다.
     * <ul>
     *   <li>간격: 가장 최근 발급 + 60초 ≤ now면 통과(정확히 60초는 통과)</li>
     *   <li>1시간: 최근 1시간 발급이 3건 미만이면 통과(정확히 1시간 전 발급은 {@code >} 조건이라 이미 빠져 있다)</li>
     *   <li>다음 발급 가능 시각 = 걸린 제한마다의 해제 시각 중 늦은 것. 1시간 해제는 최근 1시간의 3번째 최근 발급 + 1h(마지막 발급 + 1h가 아니다).
     *       {@code Retry-After}는 그때까지 남은 초를 올림, 최소 1</li>
     *   <li>종류: 1시간 한도에 걸리면 {@link LimitKind#HOURLY}, 간격에만 걸리면 {@link LimitKind#INTERVAL}</li>
     * </ul>
     */
    static LimitDecision evaluate(List<Instant> recentDesc, Instant now) {
        Instant intervalRelease = recentDesc.isEmpty() ? null : recentDesc.getFirst().plus(ISSUE_INTERVAL);
        boolean intervalBlocked = intervalRelease != null && intervalRelease.isAfter(now);
        boolean hourlyBlocked = recentDesc.size() >= HOURLY_ISSUE_LIMIT;
        if (!intervalBlocked && !hourlyBlocked) {
            return LimitDecision.ALLOWED;
        }
        Instant release = intervalRelease;
        if (hourlyBlocked) {
            Instant hourlyRelease = recentDesc.get(HOURLY_ISSUE_LIMIT - 1).plus(HOURLY_WINDOW);
            release = release == null || hourlyRelease.isAfter(release) ? hourlyRelease : release;
        }
        return new LimitDecision(hourlyBlocked ? LimitKind.HOURLY : LimitKind.INTERVAL, retryAfterSeconds(now, release));
    }

    /** {@code release}까지 남은 초 올림, 최소 1 */
    static long retryAfterSeconds(Instant now, Instant release) {
        long nanos = Duration.between(now, release).toNanos();
        long seconds = nanos <= 0 ? 0 : (nanos + 999_999_999L) / 1_000_000_000L;
        return Math.max(1, seconds);
    }

    /**
     * 인증 확인 (결정 4, SPEC §10.2 소비). 어느 단계가 실패해도 전체가 롤백된다(토큰도 소비되지 않은 상태로 돌아간다).
     * <ol>
     *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장)</li>
     *   <li>토큰 후보 조회(잠금 없음, 해시·목적). 없으면 INVALID_TOKEN</li>
     *   <li>① users {@code FOR NO KEY UPDATE}. 없으면 INVALID_TOKEN</li>
     *   <li>④ 조건부 소비(해시·목적·사용자·미사용·미폐기·{@code expires_at > now}). 0건이면 INVALID_TOKEN</li>
     *   <li>{@code email_verified_at = COALESCE(email_verified_at, now)}. 정확히 1행이 아니면 오류(롤백)</li>
     * </ol>
     * 이미 인증된 사용자의 유효한 토큰도 소비하고 성공이며 기존 인증 시각은 그대로다. 인증 완료 메일은 보내지 않는다(결정 7).
     */
    @Transactional
    public void confirm(String rawToken) {
        lockTimeout.apply();
        long userId = accountTokens.findCandidateUserId(rawToken, PURPOSE).orElseThrow(EmailVerificationWriter::invalidToken);
        users.lockForAccountUpdate(userId).orElseThrow(EmailVerificationWriter::invalidToken);
        accountTokens.consume(userId, rawToken, PURPOSE).orElseThrow(EmailVerificationWriter::invalidToken);
        if (users.markEmailVerified(userId, now()) != 1) {
            throw new IllegalStateException("email verification affected unexpected rows");
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException invalidToken() {
        return new ApiException(ErrorCode.INVALID_TOKEN);
    }
}
