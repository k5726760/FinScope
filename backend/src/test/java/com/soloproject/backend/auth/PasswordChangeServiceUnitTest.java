package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PX X3, SPEC §10.4 R10·§10.3, API §9.2): Spring 컨텍스트·DB 없이 Mockito 목과 고정 {@link Clock}의 실제 요청 제한기로
 * <ul>
 *   <li>{@link PasswordChangeService}: 불일치 예약 → 해시 조회 → BCrypt 비교 → 일치 시 되돌림 → 같은 비밀번호 검사 → 새 해시 → 쓰기 트랜잭션
 *       순서, 예약 유지·되돌림 규칙, 429·400·401·409·503 오류 계약, 비밀번호·해시 미노출, 트랜잭션 없음</li>
 *   <li>{@link PasswordChangeWriter}({@link Writer}): lock_timeout → users 잠금 → 조건부 UPDATE → 재설정 토큰 폐기 순서, 401·409, 폐기 예외 전파</li>
 *   <li>{@link AccountTokenService#revokeUnused}: 트랜잭션 밖 거부, 앱 시계(마이크로초)로 지정 목적만 폐기</li>
 * </ul>
 * 실제 PostgreSQL 잠금·경쟁·롤백은 {@code PasswordChange*IntegrationTest}에서 확인한다(이번 단계에서는 작성만).
 */
class PasswordChangeServiceUnitTest {

    private static final Instant WINDOW = Instant.parse("2026-12-10T03:00:00Z");   // 1분·15분 창의 시작
    private static final long USER_ID = 42L;
    private static final String USER_KEY = "42";
    private static final String CURRENT = "Passw0rd!old";
    private static final String NEW = "N3w-Passw0rd!";
    private static final String OLD_HASH = "$2a$10$unitTestOldHashValueAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String NEW_HASH = "$2a$10$unitTestNewHashValueBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(Clock.fixed(WINDOW, ZoneId.of("Asia/Seoul")));
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
    private final PasswordChangeWriter writer = mock(PasswordChangeWriter.class);
    private final PasswordChangeService service = new PasswordChangeService(users, encoder, limiter, lockTimeout, writer);

    PasswordChangeServiceUnitTest() {
        // 실제 AccountLockTimeout.runVoid처럼 넘겨받은 작업을 실행한다(55P03 변환은 AccountLockTimeoutUnitTest가 확인)
        doAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return null;
        }).when(lockTimeout).runVoid(anyString(), any());
    }

    private int mismatchCount(String key) {
        return RateLimiterTestAccess.currentCount(limiter, RateLimitPolicy.CURRENT_PASSWORD_MISMATCH_USER, key);
    }

    private void currentPasswordIs(String raw) {
        when(users.findPasswordHash(USER_ID)).thenReturn(Optional.of(OLD_HASH));
        when(encoder.matches(anyString(), eq(OLD_HASH))).thenAnswer(inv -> raw.equals(inv.getArgument(0)));
        when(encoder.encode(NEW)).thenReturn(NEW_HASH);
    }

    private static PasswordChangeRequest request(String current, String next) {
        return new PasswordChangeRequest(current, next);
    }

    private static void assertNoSecrets(Throwable t) {
        assertThat(String.valueOf(t.getMessage())).doesNotContain(CURRENT, NEW, OLD_HASH, NEW_HASH);
        assertThat(t.toString()).doesNotContain(CURRENT, NEW, OLD_HASH, NEW_HASH);
        if (t instanceof ApiException api && api.errors() != null) {
            assertThat(api.errors().toString()).doesNotContain(CURRENT, NEW, OLD_HASH, NEW_HASH);
        }
    }

    // ------------------------------------------------------------------ 성공

    @Test
    void successReleasesTheReservationAndRunsTheWriterAfterBothBcryptCalls() {
        currentPasswordIs(CURRENT);

        service.change(USER_ID, request(CURRENT, NEW));

        InOrder order = inOrder(users, encoder, lockTimeout, writer);
        order.verify(users).findPasswordHash(USER_ID);
        order.verify(encoder).matches(CURRENT, OLD_HASH);
        order.verify(encoder).encode(NEW);
        order.verify(lockTimeout).runVoid(eq(PasswordChangeService.OPERATION), any());
        order.verify(writer).apply(USER_ID, OLD_HASH, NEW_HASH);   // 트랜잭션 밖에서 읽은 해시를 조건으로 넘긴다
        assertThat(mismatchCount(USER_KEY)).isZero();              // 일치하면 같은 창의 예약을 되돌린다
    }

    @Test
    void successfulChangesDoNotConsumeTheMismatchLimit() {
        currentPasswordIs(CURRENT);
        for (int i = 0; i < 7; i++) {   // 한도(5)보다 많이 성공해도 막히지 않는다
            service.change(USER_ID, request(CURRENT, NEW));
        }
        assertThat(mismatchCount(USER_KEY)).isZero();
    }

    // ------------------------------------------------------------------ 불일치·한도

    @Test
    void mismatchIs400AndKeepsTheReservation() {
        currentPasswordIs(CURRENT);

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.change(USER_ID, request("Wrong-pass-1", NEW)));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        assertThat(e.errorCode().status().value()).isEqualTo(400);
        assertThat(e.getMessage()).isEqualTo("현재 비밀번호와 일치하지 않습니다. 다시 입력해 주세요.");
        assertThat(e.errors()).isNull();
        assertThat(mismatchCount(USER_KEY)).isEqualTo(1);
        verify(encoder, never()).encode(anyString());
        verifyNoInteractions(writer);
        assertNoSecrets(e);
    }

    @Test
    void afterFiveMismatchesTheSixthIs429EvenWithTheRightPasswordAndSkipsLookupAndBcrypt() {
        currentPasswordIs(CURRENT);
        for (int i = 0; i < 5; i++) {
            ApiException mismatch = catchThrowableOfType(ApiException.class,
                    () -> service.change(USER_ID, request("Wrong-pass-1", NEW)));
            assertThat(mismatch.errorCode()).isEqualTo(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        }
        org.mockito.Mockito.clearInvocations(users, encoder);

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.change(USER_ID, request(CURRENT, NEW)));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        assertThat(e.retryAfterSeconds()).isEqualTo(15 * 60);   // 창 시작 시각: 창 끝까지 15분
        verify(users, never()).findPasswordHash(anyLong());      // 예약 거부 시 업무 해시 조회·BCrypt 없음
        verify(encoder, never()).matches(any(), anyString());
        verifyNoInteractions(writer);
        assertThat(mismatchCount(USER_KEY)).isEqualTo(5);        // 거부는 세지 않는다
    }

    @Test
    void theMismatchLimitIsPerUser() {
        currentPasswordIs(CURRENT);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> service.change(USER_ID, request("Wrong-pass-1", NEW))).isInstanceOf(ApiException.class);
        }
        when(users.findPasswordHash(7L)).thenReturn(Optional.of(OLD_HASH));

        service.change(7L, request(CURRENT, NEW));   // 다른 사용자 키는 영향 없음

        assertThat(mismatchCount(USER_KEY)).isEqualTo(5);
        assertThat(mismatchCount("7")).isZero();
        verify(writer).apply(7L, OLD_HASH, NEW_HASH);
    }

    // ------------------------------------------------------------------ 일치 확인 전 오류: 예약 유지

    @Test
    void hashLookupDatabaseErrorKeepsTheReservationAndSkipsBcrypt() {
        when(users.findPasswordHash(USER_ID)).thenThrow(new DataAccessResourceFailureException("unit-test db down"));

        assertThatThrownBy(() -> service.change(USER_ID, request(CURRENT, NEW)))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(mismatchCount(USER_KEY)).isEqualTo(1);
        verifyNoInteractions(encoder, writer);
    }

    @Test
    void missingUserIs401AndKeepsTheReservation() {
        when(users.findPasswordHash(USER_ID)).thenReturn(Optional.empty());

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.change(USER_ID, request(CURRENT, NEW)));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThat(mismatchCount(USER_KEY)).isEqualTo(1);
        verifyNoInteractions(encoder, writer);
    }

    // ------------------------------------------------------------------ 일치 뒤 오류: 되돌린 예약을 다시 세지 않는다

    @Test
    void samePasswordIs400OnNewPasswordAfterTheReservationWasReleased() {
        currentPasswordIs(CURRENT);

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.change(USER_ID, request(CURRENT, CURRENT)));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(e.getMessage()).isEqualTo("현재 비밀번호와 다른 비밀번호를 입력해 주세요.");
        assertThat(e.errors()).hasSize(1);
        FieldErrorDetail d = e.errors().getFirst();
        assertThat(d.field()).isEqualTo("newPassword");
        assertThat(d.reason()).isEqualTo("must differ from the current password");
        assertThat(d.message()).isEqualTo("현재 비밀번호와 다른 비밀번호를 입력해 주세요.");
        assertThat(mismatchCount(USER_KEY)).isZero();
        verify(encoder, never()).encode(anyString());
        verifyNoInteractions(writer);
        assertThat(String.valueOf(e.getMessage())).doesNotContain(CURRENT);
        assertThat(e.errors().toString()).doesNotContain(CURRENT, OLD_HASH);
    }

    /** 같은 비밀번호 판정은 trim·대소문자 변환 없는 원문 비교다 */
    @Test
    void samenessIsAnExactStringComparison() {
        String current = "Abc12345";
        currentPasswordIs(current);
        when(encoder.encode(anyString())).thenReturn(NEW_HASH);

        service.change(USER_ID, request(current, "abc12345"));   // 대소문자만 다름 → 다른 비밀번호

        verify(writer).apply(USER_ID, OLD_HASH, NEW_HASH);
    }

    @Test
    void writerConflictBusyAndDatabaseErrorsPropagateWithoutRecountingTheReservation() {
        currentPasswordIs(CURRENT);
        RuntimeException[] failures = {new ApiException(ErrorCode.CONCURRENT_MODIFICATION),
                ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, AccountLockTimeout.TIMEOUT_SECONDS),
                new DataAccessResourceFailureException("unit-test write failure")};
        for (RuntimeException failure : failures) {
            doThrow(failure).when(writer).apply(anyLong(), anyString(), anyString());

            RuntimeException thrown = catchThrowableOfType(RuntimeException.class,
                    () -> service.change(USER_ID, request(CURRENT, NEW)));

            assertThat(thrown).as(failure.toString()).isSameAs(failure);
            assertThat(mismatchCount(USER_KEY)).as(failure.toString()).isZero();
        }
        ApiException busy = (ApiException) failures[1];
        assertThat(busy.errorCode().status().value()).isEqualTo(503);
        assertThat(busy.retryAfterSeconds()).isEqualTo(5L);
        assertThat(((ApiException) failures[0]).errorCode().status().value()).isEqualTo(409);
    }

    /** 실제 AccountLockTimeout을 거치지 않아도 503은 서비스가 바꾸지 않고 그대로 전파한다(lock 단계 매핑은 바깥 계약) */
    @Test
    void busyRaisedByTheLockWrapperPropagatesUnchanged() {
        currentPasswordIs(CURRENT);
        ApiException busy = ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, 5);
        doThrow(busy).when(lockTimeout).runVoid(eq(PasswordChangeService.OPERATION), any());

        assertThatThrownBy(() -> service.change(USER_ID, request(CURRENT, NEW))).isSameAs(busy);
        verify(encoder).encode(NEW);   // 새 해시는 잠금 대기 전에(트랜잭션 밖에서) 이미 계산됨
        assertThat(mismatchCount(USER_KEY)).isZero();
    }

    // ------------------------------------------------------------------ 구조

    @Test
    void serviceOpensNoTransaction() {
        assertThat(PasswordChangeService.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(Arrays.stream(PasswordChangeService.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Transactional.class))).isEmpty();
    }

    @Test
    void requestToStringMasksBothPasswords() {
        assertThat(request(CURRENT, NEW).toString()).doesNotContain(CURRENT, NEW)
                .isEqualTo("PasswordChangeRequest[currentPassword=***, newPassword=***]");
    }

    // ================================================================== 쓰기 트랜잭션

    @Nested
    class Writer {

        private final UserRepository writerUsers = mock(UserRepository.class);
        private final AccountTokenService accountTokens = mock(AccountTokenService.class);
        private final AccountLockTimeout writerLock = mock(AccountLockTimeout.class);
        private final PasswordChangeWriter realWriter = new PasswordChangeWriter(writerUsers, accountTokens, writerLock);

        @Test
        void appliesLockTimeoutThenLocksThenUpdatesThenRevokesResetTokens() {
            when(writerUsers.lockForAccountUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
            when(writerUsers.updatePasswordIfUnchanged(USER_ID, OLD_HASH, NEW_HASH)).thenReturn(1);

            realWriter.apply(USER_ID, OLD_HASH, NEW_HASH);

            InOrder order = inOrder(writerLock, writerUsers, accountTokens);
            order.verify(writerLock).apply();
            order.verify(writerUsers).lockForAccountUpdate(USER_ID);
            order.verify(writerUsers).updatePasswordIfUnchanged(USER_ID, OLD_HASH, NEW_HASH);
            order.verify(accountTokens).revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET);
            order.verifyNoMoreInteractions();
            verify(accountTokens, never()).revokeUnused(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION));
            verify(writerUsers, never()).incrementTokenVersion(anyLong());   // 버전은 해시 UPDATE 문장 안에서만 올린다
            verify(writerUsers, never()).incrementLedgerVersion(anyLong());
            verify(writerUsers, never()).incrementAnalysisVersion(anyLong());
        }

        @Test
        void missingUserAfterTheLockIs401AndNothingIsWritten() {
            when(writerUsers.lockForAccountUpdate(USER_ID)).thenReturn(Optional.empty());

            ApiException e = catchThrowableOfType(ApiException.class, () -> realWriter.apply(USER_ID, OLD_HASH, NEW_HASH));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);
            verify(writerUsers, never()).updatePasswordIfUnchanged(anyLong(), anyString(), anyString());
            verifyNoInteractions(accountTokens);
        }

        @Test
        void zeroUpdatedRowsIs409AndTokensAreNotRevoked() {
            when(writerUsers.lockForAccountUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
            when(writerUsers.updatePasswordIfUnchanged(USER_ID, OLD_HASH, NEW_HASH)).thenReturn(0);

            ApiException e = catchThrowableOfType(ApiException.class, () -> realWriter.apply(USER_ID, OLD_HASH, NEW_HASH));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);
            assertThat(e.errorCode().status().value()).isEqualTo(409);
            verifyNoInteractions(accountTokens);
            assertNoSecrets(e);
        }

        @Test
        void unexpectedRowCountFailsWithoutRevoking() {
            when(writerUsers.lockForAccountUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
            when(writerUsers.updatePasswordIfUnchanged(USER_ID, OLD_HASH, NEW_HASH)).thenReturn(2);

            IllegalStateException e = catchThrowableOfType(IllegalStateException.class,
                    () -> realWriter.apply(USER_ID, OLD_HASH, NEW_HASH));
            assertThat(e).isNotNull();
            assertNoSecrets(e);
            verifyNoInteractions(accountTokens);
        }

        @Test
        void revokeFailurePropagatesSoTheWholeTransactionRollsBack() {
            when(writerUsers.lockForAccountUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
            when(writerUsers.updatePasswordIfUnchanged(USER_ID, OLD_HASH, NEW_HASH)).thenReturn(1);
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test revoke failure");
            when(accountTokens.revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET)).thenThrow(failure);

            assertThatThrownBy(() -> realWriter.apply(USER_ID, OLD_HASH, NEW_HASH)).isSameAs(failure);
        }

        @Test
        void lockTimeoutFailurePreventsTheLockAndUpdate() {
            doThrow(new IllegalStateException("AccountLockTimeout.apply must be called inside a transaction"))
                    .when(writerLock).apply();

            assertThatThrownBy(() -> realWriter.apply(USER_ID, OLD_HASH, NEW_HASH)).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(writerUsers, accountTokens);
        }

        @Test
        void applyIsTransactional() throws NoSuchMethodException {
            Method apply = PasswordChangeWriter.class.getMethod("apply", long.class, String.class, String.class);
            assertThat(apply.isAnnotationPresent(Transactional.class)).isTrue();
        }
    }

    // ================================================================== 재설정 토큰 폐기 공통 메서드

    @Nested
    class RevokeUnused {

        private final AccountTokenRepository tokens = mock(AccountTokenRepository.class);
        private final Instant now = Instant.parse("2026-12-10T03:00:00.123456789Z");
        private final AccountTokenService accountTokens =
                new AccountTokenService(tokens, null, Clock.fixed(now, ZoneId.of("Asia/Seoul")));

        @Test
        void rejectsCallsOutsideATransaction() {
            assertThatThrownBy(() -> accountTokens.revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(tokens);
        }

        @Test
        void revokesOnlyTheGivenPurposeWithTheAppClockAtMicrosecondPrecision() {
            when(tokens.revokeActive(eq(USER_ID), eq(AccountTokenPurpose.PASSWORD_RESET), any())).thenReturn(1);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                assertThat(accountTokens.revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET)).isEqualTo(1);
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
            verify(tokens).revokeActive(USER_ID, AccountTokenPurpose.PASSWORD_RESET, now.truncatedTo(ChronoUnit.MICROS));
            verify(tokens, never()).revokeActive(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION), any());
        }

        @Test
        void revokeUnusedRequiresTheCallersTransaction() throws NoSuchMethodException {
            Method m = AccountTokenService.class.getMethod("revokeUnused", long.class, AccountTokenPurpose.class);
            assertThat(m.getAnnotation(Transactional.class).propagation())
                    .isEqualTo(org.springframework.transaction.annotation.Propagation.MANDATORY);
        }
    }
}
