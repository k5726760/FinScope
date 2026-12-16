package com.soloproject.backend.account.profile.image;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.user.UserRepository;

/**
 * 프로필 사진 DB 트랜잭션 (PY Y2, AGENTS §2 "PY 닉네임·프로필 사진 트랜잭션", 설계 §7.5). 닉네임 수정과 같은 순서다.
 * <ol>
 *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장)</li>
 *   <li>① users {@code FOR NO KEY UPDATE} (없으면 401). advisory 잠금 없음, {@code FOR UPDATE} 금지(승격 교착 규칙)</li>
 *   <li>{@code profile_version}과 If-Match 비교 → 다르면 409 CONCURRENT_MODIFICATION (no-op 판정보다 먼저)</li>
 *   <li>키·시각과 {@code profile_version + 1}을 한 문장으로 쓴다. 삭제할 사진이 없으면 no-op(버전 그대로)</li>
 * </ol>
 * 파일 쓰기·디코딩·삭제는 이 트랜잭션 밖이다({@link ProfileImageService}). token_version·ledger_version·analysis_version을 바꾸지 않고
 * Outbox 이벤트를 만들지 않는다. 사진 키는 닉네임과 같은 {@code profile_version}을 쓰므로 닉네임 수정과 서로 409로 충돌한다.
 */
@Service
public class ProfileImageWriter {

    /** 트랜잭션 결과: 응답 본문과, 커밋 뒤 지울 이전 파일 이름(없으면 null) */
    public record Result(MeResponse me, String previousKey) {
    }

    /**
     * 트랜잭션 완료 상태 기록 (커밋됨·롤백됨·알 수 없음). 서비스가 예외를 받았을 때 새 파일을 지워도 되는지 판단한다.
     * 등록 전에 실패하면 {@link TransactionSynchronization#STATUS_ROLLED_BACK}이 아니라 기록 없음(-1)이고, 트랜잭션 프록시가 롤백한 경우다.
     */
    public static final class Completion {
        private volatile int status = -1;

        void register() {
            status = -1;
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int s) {
                    status = s;
                }
            });
        }

        public int status() {
            return status;
        }
    }

    /** 테스트 전용 장애 주입 지점: 트랜잭션 안에서 UPDATE 직후 (DB 오류 재현). 운영에서는 아무 일도 하지 않는다 */
    interface Hook {
        Hook NONE = () -> { };

        void afterUpdate();
    }

    private final UserRepository users;
    private final AccountLockTimeout lockTimeout;
    private final Clock clock;
    private volatile Hook hook = Hook.NONE;

    public ProfileImageWriter(UserRepository users, AccountLockTimeout lockTimeout, Clock clock) {
        this.users = users;
        this.lockTimeout = lockTimeout;
        this.clock = clock;
    }

    /** 새 키로 등록·변경 */
    @Transactional
    public Result replace(long userId, long expectedProfileVersion, String newKey, Completion completion) {
        completion.register();
        UserRepository.ProfileImageState state = lockAndCheck(userId, expectedProfileVersion);
        if (users.updateProfileImage(userId, newKey, clock.instant()) != 1) {
            throw new IllegalStateException("profile image update affected unexpected rows");
        }
        hook.afterUpdate();
        return new Result(current(userId), state.getProfileImageKey());
    }

    /** 삭제. 등록된 사진이 없으면 no-op(버전 그대로, 이전 파일 없음) */
    @Transactional
    public Result remove(long userId, long expectedProfileVersion, Completion completion) {
        completion.register();
        UserRepository.ProfileImageState state = lockAndCheck(userId, expectedProfileVersion);
        if (state.getProfileImageKey() == null) {
            return new Result(current(userId), null);
        }
        if (users.updateProfileImage(userId, null, (Instant) null) != 1) {
            throw new IllegalStateException("profile image delete affected unexpected rows");
        }
        hook.afterUpdate();
        return new Result(current(userId), state.getProfileImageKey());
    }

    private UserRepository.ProfileImageState lockAndCheck(long userId, long expectedProfileVersion) {
        lockTimeout.apply();
        users.lockForAccountUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        UserRepository.ProfileImageState state = users.findProfileImageState(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (state.getProfileVersion() != expectedProfileVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        return state;
    }

    /** 이 트랜잭션에서 User 엔티티를 앞서 읽지 않았으므로 네이티브 UPDATE 뒤의 현재 값을 그대로 읽는다 */
    private MeResponse current(long userId) {
        return users.findById(userId).map(MeResponse::from)
                .orElseThrow(() -> new IllegalStateException("locked user disappeared"));
    }

    void setHook(Hook hook) {
        this.hook = hook == null ? Hook.NONE : hook;
    }
}
