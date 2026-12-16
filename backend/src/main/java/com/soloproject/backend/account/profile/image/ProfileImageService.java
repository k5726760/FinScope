package com.soloproject.backend.account.profile.image;

import java.io.IOException;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.user.UserRepository;

/**
 * 프로필 사진 조회·등록·삭제의 파일·DB 순서 조율 (PY Y2, SPEC §11.3, 설계 §5.5·§8.2). DB가 기준이고 파일은 항상 트랜잭션 밖에서 다룬다.
 * <ul>
 *   <li>등록·변경: 새 이름 예약 → 새 파일 쓰기(실패하면 일부 파일 즉시 삭제 시도, 500) → 트랜잭션 → 커밋 뒤에만 이전 파일 삭제.
 *       <b>커밋 전에는 이전 파일을 지우지 않는다.</b></li>
 *   <li>트랜잭션이 확실히 롤백되면(401·409·503 RESOURCE_BUSY·DB 오류) 새 파일을 바로 지운다. 커밋 결과를 알 수 없으면(커밋 단계 오류) 새 파일을
 *       지우지 않고 500이다(참조 중일 수 있다). 고아 정리가 DB 참조를 다시 보고 판단한다.</li>
 *   <li>파일 삭제 실패는 응답을 바꾸지 않고 WARN 로그만 남긴다(남은 파일은 DB가 참조하지 않는 고아다). 정리 작업은 실행될 때만 지운다.</li>
 *   <li>요청이 끝날 때(성공·실패 모두) 이름 예약을 푼다. 예약은 같은 JVM 안에서만 유효하다(단일 서버 전제).</li>
 * </ul>
 */
@Service
public class ProfileImageService {

    private static final Logger log = LoggerFactory.getLogger(ProfileImageService.class);

    private final UserRepository users;
    private final ProfileImageStorage storage;
    private final ProfileImageWriter writer;
    private final AccountLockTimeout lockTimeout;

    public ProfileImageService(UserRepository users, ProfileImageStorage storage, ProfileImageWriter writer,
                               AccountLockTimeout lockTimeout) {
        this.users = users;
        this.storage = storage;
        this.writer = writer;
        this.lockTimeout = lockTimeout;
    }

    /**
     * 내 사진. DB에 키가 없을 때만 비어 있다(204). 키가 있는데 파일이 없거나 읽지 못하면 데이터·저장소 불일치로 500이다.
     */
    public Optional<byte[]> read(long userId) {
        UserRepository.ProfileImageState state = users.findProfileImageState(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED));
        String key = state.getProfileImageKey();
        if (key == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(storage.read(key));
        } catch (IOException | RuntimeException e) {
            log.warn("profile image read failed name={} step=read type={}", key, e.getClass().getSimpleName());
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
    }

    /** 검증·재인코딩을 마친 JPEG로 등록·변경한다 */
    public MeResponse replace(long userId, long expectedProfileVersion, byte[] jpeg) {
        try (ProfileImageStorage.Reservation reservation = storage.reserve()) {
            String newKey = reservation.name();
            reservation.write(jpeg);   // 실패하면 일부 파일 삭제 시도 후 예외 → 500 (DB는 건드리지 않았다)
            ProfileImageWriter.Completion completion = new ProfileImageWriter.Completion();
            ProfileImageWriter.Result result;
            try {
                result = lockTimeout.run("replaceProfileImage",
                        () -> writer.replace(userId, expectedProfileVersion, newKey, completion));
            } catch (RuntimeException e) {
                if (commitUncertain(completion)) {
                    log.warn("profile image commit result unknown name={} step=commit type={}", newKey,
                            e.getClass().getSimpleName());
                    throw new ApiException(ErrorCode.INTERNAL_ERROR);
                }
                storage.deleteQuietly(newKey, "rollback");
                throw e;
            }
            deletePrevious(result.previousKey());
            return result.me();
        }
    }

    /** 삭제. 등록된 사진이 없으면 no-op */
    public MeResponse remove(long userId, long expectedProfileVersion) {
        ProfileImageWriter.Completion completion = new ProfileImageWriter.Completion();
        ProfileImageWriter.Result result = lockTimeout.run("removeProfileImage",
                () -> writer.remove(userId, expectedProfileVersion, completion));
        deletePrevious(result.previousKey());
        return result.me();
    }

    /** 커밋된 뒤에만 부른다. 실패는 WARN 로그만(고아 정리 대상) */
    private void deletePrevious(String previousKey) {
        if (previousKey != null) {
            storage.deleteQuietly(previousKey, "after-commit");
        }
    }

    /**
     * 예외를 받았을 때 커밋 여부를 확실히 모르는가. 트랜잭션 완료 상태가 "롤백됨"이거나, 동기화 등록 전(트랜잭션 시작·잠금 설정 단계)에 실패했으면
     * 확실히 롤백이다. "커밋됨"인데 예외가 났거나 "알 수 없음"이면 불확실로 본다(새 파일을 지우지 않는 쪽).
     */
    static boolean commitUncertain(ProfileImageWriter.Completion completion) {
        int status = completion.status();
        return status == TransactionSynchronization.STATUS_UNKNOWN || status == TransactionSynchronization.STATUS_COMMITTED;
    }
}
