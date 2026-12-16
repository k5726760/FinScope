package com.soloproject.backend.account.withdrawal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.soloproject.backend.account.profile.image.ProfileImageStorage;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.user.UserRepository;

/**
 * 회원 탈퇴 오케스트레이션 (PY Y3, SPEC §11.4·§11.6, API §10.4, 설계 §7.1). <b>트랜잭션을 열지 않는다</b>(BCrypt는 트랜잭션 밖, AGENTS §2).
 * <p>
 * 순서(인증·점검·엄격 DTO는 앞에서 끝남): 현재 비밀번호 불일치 사용자 한도 1 예약({@link RateLimitPolicy#CURRENT_PASSWORD_MISMATCH_USER},
 * 비밀번호 변경과 <b>같은 키 공유</b>, 초과면 429·BCrypt 안 함) → 해시·{@code token_version} 한 번 조회(행 없음 401, {@code ver} 불일치 401) →
 * BCrypt(불일치 400·예약 유지, 일치면 같은 창일 때만 예약 되돌림) → 쓰기 트랜잭션({@link WithdrawalWriter}, {@code DeadlockRetry}·55P03 → 503)
 * → 커밋이 확인된 뒤에만 업로드 원본·프로필 사진 파일 삭제(실패는 WARN, 응답은 204 그대로, 남은 파일은 기존 정리 작업 대상).
 * <p>
 * 트랜잭션이 예외로 끝나면(롤백·커밋 결과 불확실 모두) 파일을 지우지 않는다: 롤백이면 DB가 여전히 참조하고, 불확실하면 참조 중일 수 있다.
 * 비밀번호 원문·해시·파일 경로·닉네임을 로그·예외 메시지·응답에 넣지 않는다.
 */
@Service
public class WithdrawalService {

    static final String OPERATION = "withdrawAccount";
    static final String STEP_AFTER_COMMIT = "withdrawal-after-commit";

    private static final Logger log = LoggerFactory.getLogger(WithdrawalService.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final FixedWindowRateLimiter rateLimiter;
    private final AccountLockTimeout accountLockTimeout;
    private final WithdrawalWriter writer;
    private final ImportFileStorage uploadStorage;
    private final ProfileImageStorage profileImageStorage;

    public WithdrawalService(UserRepository users, PasswordEncoder passwordEncoder, FixedWindowRateLimiter rateLimiter,
                             AccountLockTimeout accountLockTimeout, WithdrawalWriter writer, ImportFileStorage uploadStorage,
                             ProfileImageStorage profileImageStorage) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
        this.accountLockTimeout = accountLockTimeout;
        this.writer = writer;
        this.uploadStorage = uploadStorage;
        this.profileImageStorage = profileImageStorage;
    }

    /**
     * @param tokenVersion 요청 JWT의 {@code ver}
     * @param requestId 서버가 직접 만든 요청 ID(없으면 null). 클라이언트 {@code X-Request-Id}는 감사에 넣지 않는다
     */
    public void withdraw(long userId, long tokenVersion, WithdrawalRequest request, String requestId) {
        RateLimitDecision mismatchSlot = rateLimiter.tryAcquire(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER,
                String.valueOf(userId));
        if (!mismatchSlot.allowed()) {
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, mismatchSlot.retryAfterSeconds());
        }
        // 잠그지 않는 조회 1회. 실패(DB 오류)·401은 예약을 되돌리지 않는다(비밀번호 변경과 같은 방향)
        UserRepository.WithdrawalState state = users.findWithdrawalState(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (state.getTokenVersion() != tokenVersion) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        String verifiedHash = state.getPasswordHash();
        if (!passwordEncoder.matches(request.currentPassword(), verifiedHash)) {
            throw new ApiException(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        }
        rateLimiter.release(mismatchSlot.reservation());

        WithdrawalWriter.Result result = accountLockTimeout.run(OPERATION,
                () -> writer.withdraw(userId, tokenVersion, verifiedHash, requestId));
        deleteFilesAfterCommit(result);
    }

    /**
     * 커밋된 뒤에만 부른다. 예외를 밖으로 내지 않는다(응답은 204 그대로). 하나가 실패해도 나머지를 계속 지운다. 실패·건너뜀은 각 저장소가 WARN으로
     * 이름·단계·예외 클래스만 기록하고, 남은 파일은 기존 정리 작업(업로드 원본 {@code ImportFileCleaner}, 사진 고아 정리 — 둘 다 스위치가 켜졌을 때)의
     * 대상이다. 경로는 각 저장소가 저장 폴더 바로 아래로만 만들고 그 밖이면 거부한다.
     */
    private void deleteFilesAfterCommit(WithdrawalWriter.Result result) {
        for (String name : result.uploadFiles()) {
            try {
                uploadStorage.deleteQuietly(name);
            } catch (RuntimeException e) {
                log.warn("withdrawal upload file delete failed step={} type={}", STEP_AFTER_COMMIT, e.getClass().getSimpleName());
            }
        }
        String imageKey = result.profileImageKey();
        if (imageKey != null) {
            try {
                profileImageStorage.deleteQuietly(imageKey, STEP_AFTER_COMMIT);
            } catch (RuntimeException e) {
                log.warn("withdrawal profile image delete failed step={} type={}", STEP_AFTER_COMMIT, e.getClass().getSimpleName());
            }
        }
    }
}
