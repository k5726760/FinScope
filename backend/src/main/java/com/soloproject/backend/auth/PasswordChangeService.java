package com.soloproject.backend.auth;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.user.UserRepository;

/**
 * 비밀번호 변경 오케스트레이션 (PX X3, SPEC §10.4 R10·§10.3, API §9.2). <b>트랜잭션을 열지 않는다</b>(BCrypt는 트랜잭션 밖, AGENTS §2).
 * <p>
 * 검사 순서 (SPEC §10.3): 1 인증(Security) → 2 전체 1분 60회({@code @RateLimited}, 본문을 읽기 전) → 3 형식({@code @Valid}) →
 * 이 클래스: 4 현재 비밀번호 불일치 사용자 한도(15분 5회) 1 예약 → 5 해시 조회·BCrypt 비교 → 6 일치면 같은 창일 때만 예약을 되돌린다 →
 * 7 같은 비밀번호 검사 → 새 해시 계산 → 짧은 쓰기 트랜잭션({@link PasswordChangeWriter}).
 * <ul>
 *   <li>불일치(400 CURRENT_PASSWORD_MISMATCH)와 일치 확인 전 오류(해시 조회 DB 오류 등)는 예약을 그대로 둔다(X2 로그인과 같은 방향).</li>
 *   <li>일치 뒤의 오류(같은 비밀번호 400, 409, 503, DB 오류)는 이미 되돌린 예약을 다시 세지 않는다.</li>
 * </ul>
 * 비밀번호 원문·해시를 로그·예외 메시지·응답에 넣지 않는다.
 */
@Service
public class PasswordChangeService {

    /** 같은 비밀번호 오류의 기계 판독용 사유 (2026-12-10 X3 사용자 확정) */
    static final String SAME_PASSWORD_REASON = "must differ from the current password";
    static final String NEW_PASSWORD_FIELD = "newPassword";
    static final String OPERATION = "changePassword";

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final FixedWindowRateLimiter rateLimiter;
    private final AccountLockTimeout accountLockTimeout;
    private final PasswordChangeWriter writer;

    public PasswordChangeService(UserRepository users, PasswordEncoder passwordEncoder, FixedWindowRateLimiter rateLimiter,
                                 AccountLockTimeout accountLockTimeout, PasswordChangeWriter writer) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
        this.accountLockTimeout = accountLockTimeout;
        this.writer = writer;
    }

    /** 성공하면 해시와 token_version이 바뀌고(현재 토큰 포함 기존 토큰 무효), 미사용 재설정 토큰이 폐기된다 */
    public void change(long userId, PasswordChangeRequest request) {
        RateLimitDecision mismatchSlot = rateLimiter.tryAcquire(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER,
                String.valueOf(userId));
        if (!mismatchSlot.allowed()) {
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, mismatchSlot.retryAfterSeconds());
        }
        // 잠그지 않는 조회. 실패(DB 오류)하면 예약을 되돌리지 않는다. 사용자가 없으면 모든 기기 로그아웃과 같이 401
        String currentHash = users.findPasswordHash(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (!passwordEncoder.matches(request.currentPassword(), currentHash)) {
            throw new ApiException(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        }
        rateLimiter.release(mismatchSlot.reservation());

        if (request.newPassword().equals(request.currentPassword())) {   // 원문 그대로 비교 (trim·정규화 없음)
            String message = InputErrorMessages.newPasswordSameAsCurrent();
            throw ApiException.invalidWithFieldMessage(message, NEW_PASSWORD_FIELD, SAME_PASSWORD_REASON);
        }
        String newHash = passwordEncoder.encode(request.newPassword());
        accountLockTimeout.runVoid(OPERATION, () -> writer.apply(userId, currentHash, newHash));
    }
}
