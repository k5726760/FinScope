package com.soloproject.backend.auth;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.user.UserRepository;

/**
 * 비밀번호 변경의 짧은 쓰기 트랜잭션 (PX X3, SPEC §10.4 R10, AGENTS §2 PX 계정 트랜잭션). {@link PasswordChangeService}와 다른 빈으로 두어
 * self-invocation 없이 트랜잭션 프록시를 거친다. BCrypt 비교·새 해시 계산은 호출자가 트랜잭션 밖에서 끝낸 뒤 부른다.
 * <ol>
 *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장, SPEC §10.8)</li>
 *   <li>① users {@code FOR NO KEY UPDATE} (없으면 401, 모든 기기 로그아웃과 같음)</li>
 *   <li>해시가 트랜잭션 밖에서 읽은 값과 같을 때만 해시 갱신과 {@code token_version + 1}을 한 문장으로 (0건이면 409)</li>
 *   <li>④ 미사용 {@code PASSWORD_RESET} 토큰 폐기 (이메일 인증 토큰은 그대로)</li>
 * </ol>
 * 어느 단계가 실패해도 전체가 롤백된다. 55P03은 바깥의 {@link AccountLockTimeout#run}이 503으로 바꾸고, 40P01은 기존 DeadlockRetry가 새
 * 트랜잭션으로 1회 재시도한다(재시도에서도 같은 해시 조건을 다시 확인한다). ledger_version·analysis_version·Outbox는 건드리지 않는다.
 */
@Service
public class PasswordChangeWriter {

    private final UserRepository users;
    private final AccountTokenService accountTokens;
    private final AccountLockTimeout lockTimeout;

    public PasswordChangeWriter(UserRepository users, AccountTokenService accountTokens, AccountLockTimeout lockTimeout) {
        this.users = users;
        this.accountTokens = accountTokens;
        this.lockTimeout = lockTimeout;
    }

    @Transactional
    public void apply(long userId, String expectedHash, String newHash) {
        lockTimeout.apply();
        users.lockForAccountUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        int updated = users.updatePasswordIfUnchanged(userId, expectedHash, newHash);
        if (updated == 0) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        if (updated != 1) {
            throw new IllegalStateException("password update affected unexpected rows");
        }
        accountTokens.revokeUnused(userId, AccountTokenPurpose.PASSWORD_RESET);
    }
}
