package com.soloproject.backend.account.password;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (2026-12-24, SPEC §11.4·§10.3): Spring 컨텍스트·DB 없이 Mockito 목과 고정 {@link Clock}의 실제 요청 제한기로
 * {@link PasswordVerificationService}의 순서, 두 한도(전체 시도 10회는 되돌리지 않음, 불일치 5회는 비밀번호 변경·탈퇴와 같은 키), 한도 초과 시 조회와
 * BCrypt를 하지 않는 것, 읽기 한 번 말고는 아무것도 하지 않는 것을 확인한다.
 */
class PasswordVerificationServiceUnitTest {

    private static final Instant WINDOW = Instant.parse("2026-12-24T03:00:00Z");
    private static final long USER_ID = 77L;
    private static final long VER = 3L;
    private static final String PASSWORD = "Passw0rd!pv";
    private static final String WRONG = "Wrong-pass-pv";
    private static final String HASH = "$2a$10$unitTestVerifyHashAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(Clock.fixed(WINDOW, ZoneId.of("Asia/Seoul")));
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final PasswordVerificationService service = new PasswordVerificationService(users, encoder, limiter);

    private static UserRepository.WithdrawalState state(long ver) {
        return new UserRepository.WithdrawalState() {
            @Override
            public String getPasswordHash() {
                return HASH;
            }

            @Override
            public long getTokenVersion() {
                return ver;
            }
        };
    }

    private void given(long ver) {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(ver)));
        when(encoder.matches(PASSWORD, HASH)).thenReturn(true);
    }

    private void verifyPassword(String password) {
        service.verify(USER_ID, VER, new PasswordVerificationRequest(password));
    }

    private ApiException failure(String password) {
        return catchThrowableOfType(ApiException.class, () -> verifyPassword(password));
    }

    private int count(RateLimitPolicy policy) {
        return RateLimiterTestAccess.currentCount(limiter, policy, String.valueOf(USER_ID));
    }

    @Test
    void aMatchOnlyReadsOnceCountsTheAttemptAndReleasesTheMismatchReservation() {
        given(VER);

        verifyPassword(PASSWORD);

        verify(users).findWithdrawalState(USER_ID);
        verify(encoder).matches(PASSWORD, HASH);
        verifyNoMoreInteractions(users, encoder);   // 쓰기·새 해시 계산 없음
        assertThat(count(RateLimitPolicy.PASSWORD_VERIFICATION_USER)).isOne();
        assertThat(count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)).isZero();
    }

    @Test
    void aMismatchIs400WithTheSharedMessageAndKeepsBothCounts() {
        given(VER);

        ApiException e = failure(WRONG);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        assertThat(e.getMessage()).isEqualTo("현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(count(RateLimitPolicy.PASSWORD_VERIFICATION_USER)).isOne();
        assertThat(count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)).isOne();
    }

    @Test
    void theEleventhAttemptIs429EvenWhenEveryAttemptMatchedAndSkipsLookupAndBcrypt() {
        given(VER);
        for (int i = 0; i < 10; i++) {
            verifyPassword(PASSWORD);
        }

        ApiException e = failure(PASSWORD);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        assertThat(e.retryAfterSeconds()).isEqualTo(900L);
        verify(users, times(10)).findWithdrawalState(USER_ID);
        verify(encoder, times(10)).matches(PASSWORD, HASH);
        assertThat(count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)).isZero();   // 시도 한도로 막히면 불일치 예약을 하지 않는다
    }

    @Test
    void afterFiveSharedMismatchesTheNextRequestIs429WithoutLookupOrBcrypt() {
        for (int i = 0; i < 5; i++) {   // 비밀번호 변경·탈퇴가 남긴 실패도 같은 키다
            assertThat(limiter.tryAcquire(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, String.valueOf(USER_ID)).allowed()).isTrue();
        }

        ApiException e = failure(PASSWORD);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        assertThat(e.retryAfterSeconds()).isEqualTo(900L);
        verifyNoInteractions(users, encoder);
    }

    @Test
    void aMissingUserOrAStaleTokenVersionIs401BeforeBcrypt() {
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.empty());
        assertThat(failure(PASSWORD).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(VER + 1)));
        assertThat(failure(PASSWORD).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);

        verifyNoInteractions(encoder);
        assertThat(count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)).isEqualTo(2);   // 일치 확인 전 오류는 되돌리지 않음
    }

    @Test
    void aLookupFailurePropagatesAndKeepsTheReservation() {
        when(users.findWithdrawalState(USER_ID)).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> verifyPassword(PASSWORD)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(count(RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER)).isOne();
        verifyNoInteractions(encoder);
    }

    @Test
    void theServiceOpensNoTransactionAndTheRequestNeverPrintsThePassword() {
        assertThat(PasswordVerificationService.class.isAnnotationPresent(Transactional.class)).isFalse();
        for (Method m : PasswordVerificationService.class.getDeclaredMethods()) {
            assertThat(m.isAnnotationPresent(Transactional.class)).as(m.getName()).isFalse();
        }
        assertThat(new PasswordVerificationRequest(PASSWORD).toString()).doesNotContain(PASSWORD).contains("***");
        assertThat(Arrays.stream(PasswordVerificationRequest.class.getRecordComponents()).map(c -> c.getName()))
                .containsExactly("currentPassword");   // 사용자 id를 받지 않는다
        when(users.findWithdrawalState(USER_ID)).thenReturn(Optional.of(state(VER)));
        when(encoder.matches(anyString(), anyString())).thenReturn(false);
        assertThat(failure(WRONG).toString()).doesNotContain(WRONG, HASH);
    }
}
