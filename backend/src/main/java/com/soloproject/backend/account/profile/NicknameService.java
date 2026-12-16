package com.soloproject.backend.account.profile;

import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.user.UserRepository;

/**
 * 닉네임 수정 트랜잭션 (PY Y1, SPEC §11.2, AGENTS §2 "PY 닉네임·프로필 사진 트랜잭션", 설계 §5.4).
 * <ol>
 *   <li>{@code SET LOCAL lock_timeout = '5s'} (첫 문장)</li>
 *   <li>① users {@code FOR NO KEY UPDATE} (없으면 401). advisory 잠금 없음, {@code FOR UPDATE} 금지(승격 교착 규칙)</li>
 *   <li>{@code profile_version}과 If-Match 비교 → 다르면 409 CONCURRENT_MODIFICATION (no-op 판정보다 먼저)</li>
 *   <li>정규화한 값이 지금 값과 같으면 no-op(버전 그대로), 다르면 {@code nickname}과 {@code profile_version + 1}을 한 문장으로 쓴다</li>
 * </ol>
 * token_version·ledger_version·analysis_version을 바꾸지 않고 Outbox 이벤트를 만들지 않는다(같은 JWT 계속 유효). 잠금 대기 초과(55P03)는 이
 * 트랜잭션이 롤백된 뒤 바깥의 {@link AccountLockTimeout#run}이 503 RESOURCE_BUSY로 바꾼다.
 */
@Service
public class NicknameService {

    private final UserRepository users;
    private final AccountLockTimeout lockTimeout;

    public NicknameService(UserRepository users, AccountLockTimeout lockTimeout) {
        this.users = users;
        this.lockTimeout = lockTimeout;
    }

    @Transactional
    public MeResponse update(long userId, long expectedProfileVersion, NicknamePatch patch) {
        lockTimeout.apply();
        users.lockForAccountUpdate(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        UserRepository.ProfileState state = users.findProfileState(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        if (state.getProfileVersion() != expectedProfileVersion) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
        if (!Objects.equals(state.getNickname(), patch.value())) {
            if (users.updateNickname(userId, patch.value()) != 1) {
                throw new IllegalStateException("nickname update affected unexpected rows");
            }
        }
        // 이 트랜잭션에서 User 엔티티를 앞서 읽지 않았으므로 네이티브 UPDATE 뒤의 현재 값을 그대로 읽는다
        return users.findById(userId).map(MeResponse::from)
                .orElseThrow(() -> new IllegalStateException("locked user disappeared"));
    }
}
