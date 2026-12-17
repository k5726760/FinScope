package com.soloproject.backend.account.withdrawal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.account.profile.image.ProfileImageStorage;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.importbatch.ImportFileStorage;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PY Y3, SPEC §11.4·§11.6, 설계 §7.1·§10.3): Spring 컨텍스트·DB 없이 Mockito 목과 고정 {@link Clock}의 실제 요청 제한기로
 * {@link WithdrawalService}의 순서(불일치 예약 → 해시·버전 조회 → ver 확인 → BCrypt → 되돌림 → 쓰기 트랜잭션 → 커밋 후 파일 삭제), 예약을
 * 비밀번호 변경과 같은 키({@link RateLimitPolicy#CURRENT_PASSWORD_MISMATCH_USER})에 남기는지, 불일치·401이면 트랜잭션·파일 삭제가 없는지,
 * 트랜잭션이 예외로 끝나면(롤백·커밋 결과 불확실) 파일을 지우지 않는지, 파일 삭제 실패가 응답을 바꾸지 않는지 확인한다.
 * 실제 잠금·경쟁·삭제는 {@code Withdrawal*Y3IntegrationTest}.
 */
class WithdrawalServiceY3UnitTest {

    private static final Instant WINDOW = Instant.parse("2026-12-16T03:00:00Z");
    private static final long USER_ID = 77L;
    private static final String USER_KEY = "77";
    private static final long VER = 3L;
    private static final String PASSWORD = "Passw0rd!y3";
    private static final String HASH = "$2a$10$unitTestWithdrawHashAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String CSV = "0b0b0b0b-0000-4000-8000-000000000001.csv";
    private static final String PHOTO = "0c0c0c0c-0000-4000-8000-000000000002.jpg";

    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(Clock.fixed(WINDOW, ZoneId.of("Asia/Seoul")));
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
    private final WithdrawalWriter writer = mock(WithdrawalWriter.class);
    private final ImportFileStorage uploads = mock(ImportFileStorage.class);
    private final ProfileImageStorage photos = mock(ProfileImageStorage.class);
    private final WithdrawalService service = new WithdrawalService(users, encoder, limiter, lockTimeout, writer, uploads, photos);

    WithdrawalServiceY3UnitTest() {
        // 실제 AccountLockTimeout.run처럼 넘겨받은 작업을 실행한다(55P03 변환은 AccountLockTimeoutUnitTest가 확인)
        doAnswer(inv -> inv.<Supplier<?>>getArgument(1).get()).when(lockTimeout).run(anyString(), any());
    }

    private static UserRepository.WithdrawalState state(String hash, long ver) {
        return new UserRepository.WithdrawalState() {
            @Override
            public String getPasswordHash() {
                return hash;
            }

            @Override
            public long getTokenVersion() {
                return ver;
            }
        };
    }

    private int mismatchCount() {
        return RateLimiterTestAccess.currentCount(limiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, USER_KEY);
    }

    private void withdraw(String password) {
        service.withdraw(USER_ID, VER, new WithdrawalRequest(password), "srv-req-1");
    }

    @Test
    void successRunsInOrderReleasesTheReservationAndDeletesFilesOnlyAfterTheWriterReturns() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER)));
        when(encoder.matches(PASSWORD, HASH)).thenReturn(true);
        when(writer.withdraw(USER_ID, VER, HASH, "srv-req-1")).thenReturn(new WithdrawalWriter.Result(List.of(CSV), PHOTO));

        withdraw(PASSWORD);

        InOrder order = inOrder(users, encoder, lockTimeout, writer, uploads, photos);
        order.verify(users).findWithdrawalState(USER_ID);
        order.verify(encoder).matches(PASSWORD, HASH);
        order.verify(lockTimeout).run(eq(WithdrawalService.OPERATION), any());
        order.verify(writer).withdraw(USER_ID, VER, HASH, "srv-req-1");
        order.verify(uploads).deleteQuietly(CSV);
        order.verify(photos).deleteQuietly(PHOTO, WithdrawalService.STEP_AFTER_COMMIT);
        assertThat(mismatchCount()).isZero();                                   // 일치 → 같은 창이면 되돌림
    }

    @Test
    void aWrongPasswordIs400KeepsTheSharedReservationAndOpensNoTransaction() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER)));
        when(encoder.matches("Wrong-pass-1", HASH)).thenReturn(false);

        ApiException e = catchThrowableOfType(ApiException.class, () -> withdraw("Wrong-pass-1"));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        assertThat(e.getMessage()).isEqualTo("현재 비밀번호가 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(mismatchCount()).isEqualTo(1);                               // 비밀번호 변경과 같은 키에 남는다
        verifyNoInteractions(lockTimeout, writer, uploads, photos);
    }

    @Test
    void afterFiveSharedMismatchesTheNextRequestIs429WithoutLookupOrBcrypt() {
        for (int i = 0; i < 5; i++) {   // 다른 기능(비밀번호 변경)이 남긴 실패도 같은 키라 함께 센다
            assertThat(limiter.tryAcquire(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, USER_KEY).allowed()).isTrue();
        }

        ApiException e = catchThrowableOfType(ApiException.class, () -> withdraw(PASSWORD));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        assertThat(e.retryAfterSeconds()).isEqualTo(900L);
        verifyNoInteractions(users, encoder, lockTimeout, writer, uploads, photos);
    }

    @Test
    void aMissingUserOrAStaleTokenVersionIs401BeforeBcrypt() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.empty());
        assertThat(catchThrowableOfType(ApiException.class, () -> withdraw(PASSWORD)).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);

        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER + 1)));
        assertThat(catchThrowableOfType(ApiException.class, () -> withdraw(PASSWORD)).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);

        verifyNoInteractions(encoder, lockTimeout, writer, uploads, photos);
        assertThat(mismatchCount()).isEqualTo(2);                               // 일치 확인 전 오류는 되돌리지 않음(비밀번호 변경과 같음)
    }

    @Test
    void aLookupFailureKeepsTheReservationAndPropagates() {
        when(users.findWithdrawalState(USER_ID)).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> withdraw(PASSWORD)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(mismatchCount()).isEqualTo(1);
        verifyNoInteractions(encoder, writer, uploads, photos);
    }

    @Test
    void whenTheTransactionEndsWithAnExceptionNoFileIsDeletedAndTheReservationStaysReleased() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER)));
        when(encoder.matches(PASSWORD, HASH)).thenReturn(true);
        for (RuntimeException failure : List.of(new ApiException(ErrorCode.LAST_ADMIN_REQUIRED, ErrorCode.LAST_ADMIN_WITHDRAWAL_MESSAGE),
                new ApiException(ErrorCode.CONCURRENT_MODIFICATION), new ApiException(ErrorCode.UNAUTHORIZED),
                ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, 5),
                new IllegalStateException("commit outcome unknown"))) {
            doThrow(failure).when(writer).withdraw(USER_ID, VER, HASH, "srv-req-1");   // 이미 스텁된 목을 부르지 않고 다시 스텁

            assertThatThrownBy(() -> withdraw(PASSWORD)).isSameAs(failure);
        }
        verifyNoInteractions(uploads, photos);                                  // 롤백·불확실 모두 파일을 지우지 않는다
        assertThat(mismatchCount()).isZero();                                   // 일치 뒤의 실패는 다시 세지 않는다
    }

    @Test
    void fileDeleteFailuresAfterCommitDoNotChangeTheResultAndEveryFileIsAttempted() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER)));
        when(encoder.matches(PASSWORD, HASH)).thenReturn(true);
        String csv2 = "0b0b0b0b-0000-4000-8000-000000000003.csv";
        when(writer.withdraw(USER_ID, VER, HASH, "srv-req-1")).thenReturn(new WithdrawalWriter.Result(List.of(CSV, csv2), PHOTO));
        doThrow(new IllegalArgumentException("path outside storage")).when(uploads).deleteQuietly(CSV);
        when(uploads.deleteQuietly(csv2)).thenReturn(false);
        doThrow(new IllegalStateException("io")).when(photos).deleteQuietly(PHOTO, WithdrawalService.STEP_AFTER_COMMIT);

        withdraw(PASSWORD);                                                     // 예외 없음 → 컨트롤러는 204

        verify(uploads).deleteQuietly(CSV);
        verify(uploads).deleteQuietly(csv2);
        verify(photos).deleteQuietly(PHOTO, WithdrawalService.STEP_AFTER_COMMIT);
    }

    @Test
    void noPhotoMeansNoPhotoDeleteCall() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(HASH, VER)));
        when(encoder.matches(PASSWORD, HASH)).thenReturn(true);
        when(writer.withdraw(USER_ID, VER, HASH, null)).thenReturn(new WithdrawalWriter.Result(List.of(), null));

        service.withdraw(USER_ID, VER, new WithdrawalRequest(PASSWORD), null);

        verify(photos, never()).deleteQuietly(anyString(), anyString());
        verifyNoInteractions(uploads);
    }

    @Test
    void theServiceOpensNoTransactionAndTheWriterDoes() throws Exception {
        for (Method m : WithdrawalService.class.getDeclaredMethods()) {
            assertThat(m.isAnnotationPresent(Transactional.class)).as(m.getName()).isFalse();
        }
        assertThat(WithdrawalService.class.isAnnotationPresent(Transactional.class)).isFalse();
        Method w = WithdrawalWriter.class.getMethod("withdraw", long.class, long.class, String.class, String.class);
        assertThat(w.isAnnotationPresent(Transactional.class)).isTrue();
    }

    @Test
    void theRequestNeverPrintsThePassword() {
        assertThat(new WithdrawalRequest(PASSWORD).toString()).doesNotContain(PASSWORD).contains("***");
        assertThat(Arrays.stream(WithdrawalRequest.class.getRecordComponents()).map(c -> c.getName()))
                .containsExactly("currentPassword");                            // 사용자 id를 받지 않는다
    }

    @Test
    void userCreatedAtIsKstSecondsIso() {
        OffsetDateTime utc = OffsetDateTime.of(2026, 12, 15, 23, 59, 58, 987_654_000, ZoneOffset.UTC);
        assertThat(WithdrawalWriter.formatCreatedAt(utc)).isEqualTo("2026-12-16T08:59:58+09:00");
    }
}
