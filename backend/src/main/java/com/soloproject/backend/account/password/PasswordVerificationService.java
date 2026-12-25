package com.soloproject.backend.account.password;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.user.UserRepository;

/**
 * 현재 비밀번호 확인 (SPEC §11.4·§10.3, API §10.6). 읽기만 한다: DB·토큰·세션·감사 기록·파일을 바꾸지 않고, 바뀌는 상태는 메모리 요청 제한
 * 카운터뿐이다. 확인에 성공해도 다른 작업의 권한이 생기지 않으며, 회원 탈퇴는 자기 요청에서 비밀번호와 모든 조건을 다시 확인한다.
 * <p>
 * 순서: 전체 시도 한도 1({@link RateLimitPolicy#PASSWORD_VERIFICATION_USER}, 결과와 관계없이 세고 되돌리지 않음) → 불일치 한도 1 예약
 * ({@link RateLimitPolicy#CURRENT_PASSWORD_MISMATCH_USER}, 비밀번호 변경·회원 탈퇴와 <b>같은 키 공유</b>) → 해시·{@code token_version} 한 번
 * 조회(행 없음·{@code ver} 불일치 401) → BCrypt(불일치 400·예약 유지, 일치면 같은 창일 때만 불일치 예약을 되돌림). 한도를 넘으면 조회와 BCrypt를
 * 하지 않는다. 비밀번호 원문·해시를 로그·예외 메시지·응답에 넣지 않는다.
 */
@Service
public class PasswordVerificationService {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final FixedWindowRateLimiter rateLimiter;

    public PasswordVerificationService(UserRepository users, PasswordEncoder passwordEncoder, FixedWindowRateLimiter rateLimiter) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
    }

    /** @param tokenVersion 요청 JWT의 {@code ver} */
    public void verify(long userId, long tokenVersion, PasswordVerificationRequest request) {
        acquire(RateLimitPolicy.PASSWORD_VERIFICATION_USER, userId);
        RateLimitDecision mismatchSlot = acquire(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, userId);
        // 잠그지 않는 조회 1회. 실패(DB 오류)·401은 예약을 되돌리지 않는다(비밀번호 변경·회원 탈퇴와 같은 방향)
        UserRepository.WithdrawalState state = users.findWithdrawalState(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (state.getTokenVersion() != tokenVersion) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        if (!passwordEncoder.matches(request.currentPassword(), state.getPasswordHash())) {
            throw new ApiException(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        }
        rateLimiter.release(mismatchSlot.reservation());
    }

    private RateLimitDecision acquire(RateLimitPolicy policy, long userId) {
        RateLimitDecision decision = rateLimiter.tryAcquire(policy, String.valueOf(userId));
        if (!decision.allowed()) {
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, decision.retryAfterSeconds());
        }
        return decision;
    }
}
