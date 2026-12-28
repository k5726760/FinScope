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
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.auth.dto.PasswordResetAcceptedResponse;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.PasswordResetVerificationRequest;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimited;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.mail.AccountMailProperties;
import com.soloproject.backend.user.User;
import com.soloproject.backend.user.UserRepository;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 단위 테스트 (PX X4, SPEC §10.2·§10.3·§10.4 R11·R13·S7, API §9.2): Spring 컨텍스트·DB·SMTP 없이 Mockito 목과 고정 {@link Clock}으로
 * <ul>
 *   <li>{@link PasswordResetService}: 요청은 쓰기 트랜잭션을 잠금 대기 제한으로 감싸고, 그 변환 결과인 503 RESOURCE_BUSY만 같은 202로
 *       흡수한다(다른 오류는 그대로). 확인은 발급 형식 검사 → 사전 조회 → BCrypt(트랜잭션 밖) → 쓰기 트랜잭션 순서이고, 쓸 수 없는 토큰은
 *       BCrypt 없이 INVALID_TOKEN이다. 확인의 503은 흡수하지 않는다.</li>
 *   <li>{@link PasswordResetController}({@link Controller}): 같은 202 본문, 요청 제한 정책 연결, 공개 경로 상수</li>
 *   <li>{@link PasswordResetWriter}({@link Writer}): lock_timeout → 조회 → users 잠금 → 한도 확인 → 발급 → 메일 등록 순서, 한도 초과·
 *       사용자 없음의 무변경, 확인 트랜잭션의 lock_timeout → 후보 → 잠금 → 소비 → 갱신 → 폐기 → 메일 순서와 단계별 실패 전파</li>
 *   <li>{@link AccountTokenService#countIssuedWithin}({@link CountIssuedWithin}): 트랜잭션 밖 거부, 앱 시계(마이크로초) 기준 창</li>
 * </ul>
 * 실제 PostgreSQL 잠금·경쟁·롤백·메일 캡처는 {@code PasswordReset*IntegrationTest}에서 확인한다(이번 단계에서는 작성만).
 */
class PasswordResetServiceUnitTest {

    private static final String EMAIL = "x4-unit@example.com";
    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";   // 43자 Base64URL
    private static final String NEW = "N3w-Passw0rd!";
    private static final String NEW_HASH = "$2a$10$unitTestNewHashValueBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
    private final PasswordResetWriter writer = mock(PasswordResetWriter.class);
    private final PasswordResetService service = new PasswordResetService(encoder, lockTimeout, writer);

    PasswordResetServiceUnitTest() {
        // 실제 AccountLockTimeout.runVoid처럼 넘겨받은 작업을 실행한다(55P03 변환 자체는 AccountLockTimeoutUnitTest가 확인)
        doAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return null;
        }).when(lockTimeout).runVoid(anyString(), any());
        when(encoder.encode(NEW)).thenReturn(NEW_HASH);
    }

    private static void assertNoSecrets(Throwable t) {
        assertThat(String.valueOf(t.getMessage())).doesNotContain(TOKEN, NEW, NEW_HASH, EMAIL);
        assertThat(t.toString()).doesNotContain(TOKEN, NEW, NEW_HASH, EMAIL);
    }

    private static ApiException busy() {
        return ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, AccountLockTimeout.TIMEOUT_SECONDS);
    }

    // ================================================================== 재설정 요청

    @Nested
    class Request {

        private Logger logger;
        private ListAppender<ILoggingEvent> logs;

        @BeforeEach
        void captureLogs() {
            logger = (Logger) LoggerFactory.getLogger(PasswordResetService.class);
            logs = new ListAppender<>();
            logs.start();
            logger.addAppender(logs);
        }

        @AfterEach
        void detach() {
            logger.detachAppender(logs);
        }

        @Test
        void runsTheWriterInsideTheLockTimeoutWrapperWithoutBcrypt() {
            service.request(new PasswordResetRequest(EMAIL));

            InOrder order = inOrder(lockTimeout, writer);
            order.verify(lockTimeout).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());
            order.verify(writer).issue(EMAIL);   // 값을 바꾸지 않고 넘긴다(trim·소문자 변환 없음)
            verifyNoInteractions(encoder);
            assertThat(logs.list).isEmpty();
        }

        @Test
        void theEmailIsPassedAsIsWithoutNormalization() {
            service.request(new PasswordResetRequest("X4-Unit@Example.COM"));
            verify(writer).issue("X4-Unit@Example.COM");
        }

        @Test
        void resourceBusyFromTheLockTimeoutWrapperIsAbsorbedWithASanitizedWarning() {
            doThrow(busy()).when(lockTimeout).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());

            service.request(new PasswordResetRequest(EMAIL));   // 예외 없음 → 컨트롤러는 같은 202

            assertThat(logs.list).hasSize(1);
            ILoggingEvent e = logs.list.getFirst();
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).isEqualTo("password reset request not issued reason=LOCK_TIMEOUT");
            assertThat(e.getThrowableProxy()).isNull();                    // 스택 트레이스·예외 메시지 없음
            assertThat(e.getFormattedMessage()).doesNotContain(EMAIL, "55P03", "users");
        }

        @Test
        void otherApiErrorsAreNotTurnedInto202() {
            for (ErrorCode code : List.of(ErrorCode.INTERNAL_ERROR, ErrorCode.TOO_MANY_REQUESTS, ErrorCode.ANALYTICS_UNAVAILABLE,
                    ErrorCode.ANALYSIS_IN_PROGRESS)) {
                ApiException other = new ApiException(code);
                doThrow(other).when(lockTimeout).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());
                assertThatThrownBy(() -> service.request(new PasswordResetRequest(EMAIL))).as(code.name()).isSameAs(other);
            }
            assertThat(logs.list).isEmpty();
        }

        @Test
        void unconvertedDatabaseErrorsPropagateEvenWithLockNotAvailableState() {
            // AccountLockTimeout을 거치지 않은(변환되지 않은) 예외는 SQLSTATE와 관계없이 흡수하지 않는다
            CannotAcquireLockException raw = new CannotAcquireLockException("unit",
                    new SQLException("unit", AccountLockTimeout.LOCK_NOT_AVAILABLE_SQLSTATE));
            doThrow(raw).when(lockTimeout).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());
            assertThatThrownBy(() -> service.request(new PasswordResetRequest(EMAIL))).isSameAs(raw);

            DataAccessResourceFailureException down = new DataAccessResourceFailureException("unit-test db down");
            doThrow(down).when(lockTimeout).runVoid(eq(PasswordResetService.REQUEST_OPERATION), any());
            assertThatThrownBy(() -> service.request(new PasswordResetRequest(EMAIL))).isSameAs(down);
            assertThat(logs.list).isEmpty();
        }

        @Test
        void writerErrorsInsideTheWrapperPropagate() {
            IllegalStateException failure = new IllegalStateException("unit-test writer failure");
            doThrow(failure).when(writer).issue(EMAIL);
            assertThatThrownBy(() -> service.request(new PasswordResetRequest(EMAIL))).isSameAs(failure);
        }
    }

    // ================================================================== 재설정 확인

    @Nested
    class Confirm {

        @Test
        void successChecksTheCandidateThenHashesOutsideTheTransactionThenWrites() {
            when(writer.hasCandidate(TOKEN)).thenReturn(true);

            service.confirm(new PasswordResetConfirmRequest(TOKEN, NEW));

            InOrder order = inOrder(writer, encoder, lockTimeout);
            order.verify(writer).hasCandidate(TOKEN);
            order.verify(encoder).encode(NEW);
            order.verify(lockTimeout).runVoid(eq(PasswordResetService.CONFIRM_OPERATION), any());
            order.verify(writer).confirm(TOKEN, NEW_HASH);   // 쓰기 트랜잭션에는 계산된 해시만 넘긴다
            verify(writer, never()).confirm(anyString(), eq(NEW));
            verify(encoder, never()).matches(any(), any());   // 현재 비밀번호를 확인하지 않는다(같은 비밀번호 재설정 허용)
        }

        @Test
        void malformedTokensAreInvalidWithoutDatabaseOrBcrypt() {
            List<String> malformed = List.of("a", TOKEN.substring(1), TOKEN + "A", "+" + TOKEN.substring(1), "/" + TOKEN.substring(1),
                    "=" + TOKEN.substring(1), " " + TOKEN.substring(1), TOKEN.substring(1) + " ", "." + TOKEN.substring(1),
                    "가" + TOKEN.substring(1), "x".repeat(256));
            for (String raw : malformed) {
                ApiException e = catchThrowableOfType(ApiException.class,
                        () -> service.confirm(new PasswordResetConfirmRequest(raw, NEW)));
                assertThat(e).as(raw).isNotNull();
                assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
                assertThat(String.valueOf(e.getMessage())).doesNotContain(raw);
            }
            verifyNoInteractions(writer, encoder, lockTimeout);
        }

        @Test
        void noCandidateIsInvalidWithoutBcryptOrTheWriteTransaction() {
            when(writer.hasCandidate(TOKEN)).thenReturn(false);

            ApiException e = catchThrowableOfType(ApiException.class, () -> service.confirm(new PasswordResetConfirmRequest(TOKEN, NEW)));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
            assertThat(e.errorCode().status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.getMessage()).isEqualTo("링크가 만료되었거나 사용할 수 없습니다.");
            assertNoSecrets(e);
            verifyNoInteractions(encoder, lockTimeout);
            verify(writer, never()).confirm(anyString(), anyString());
        }

        @Test
        void invalidTokenFromTheWriteTransactionPropagatesUnchanged() {
            when(writer.hasCandidate(TOKEN)).thenReturn(true);
            ApiException invalid = PasswordResetWriter.invalidToken();
            doThrow(invalid).when(writer).confirm(TOKEN, NEW_HASH);

            assertThatThrownBy(() -> service.confirm(new PasswordResetConfirmRequest(TOKEN, NEW))).isSameAs(invalid);
        }

        @Test
        void resourceBusyIsNotAbsorbedForConfirm() {
            when(writer.hasCandidate(TOKEN)).thenReturn(true);
            ApiException busy = busy();
            doThrow(busy).when(lockTimeout).runVoid(eq(PasswordResetService.CONFIRM_OPERATION), any());

            ApiException e = catchThrowableOfType(ApiException.class, () -> service.confirm(new PasswordResetConfirmRequest(TOKEN, NEW)));

            assertThat(e).isSameAs(busy);
            assertThat(e.errorCode()).isEqualTo(ErrorCode.RESOURCE_BUSY);
            assertThat(e.retryAfterSeconds()).isEqualTo(5L);
        }

        @Test
        void writeFailuresPropagate() {
            when(writer.hasCandidate(TOKEN)).thenReturn(true);
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test failure");
            doThrow(failure).when(writer).confirm(TOKEN, NEW_HASH);
            assertThatThrownBy(() -> service.confirm(new PasswordResetConfirmRequest(TOKEN, NEW))).isSameAs(failure);
        }

        @Test
        void issuedTokensMatchTheIssuableFormat() {
            AccountTokenCodec codec = new AccountTokenCodec();
            for (int i = 0; i < 200; i++) {
                assertThat(PasswordResetService.isIssuableFormat(codec.newRawToken())).isTrue();
            }
            assertThat(PasswordResetService.isIssuableFormat(TOKEN)).isTrue();
            assertThat(PasswordResetService.isIssuableFormat(null)).isFalse();
            assertThat(PasswordResetService.isIssuableFormat("")).isFalse();
        }
    }

    // ================================================================== 컨트롤러

    @Nested
    class Controller {

        private final PasswordResetService mockService = mock(PasswordResetService.class);
        private final PasswordResetController controller = new PasswordResetController(mockService);

        @Test
        void requestAlwaysReturnsTheSameAcceptedBody() {
            PasswordResetAcceptedResponse first = controller.request(new PasswordResetRequest(EMAIL));
            PasswordResetAcceptedResponse second = controller.request(new PasswordResetRequest("nobody@example.com"));

            assertThat(first).isEqualTo(second);
            assertThat(first.message()).isEqualTo("입력한 이메일로 안내를 보냈습니다. 메일이 오지 않으면 잠시 후 다시 요청해 주세요.");
            verify(mockService).request(new PasswordResetRequest(EMAIL));
        }

        @Test
        void confirmDelegatesAndHasNoBody() throws NoSuchMethodException {
            controller.confirm(new PasswordResetConfirmRequest(TOKEN, NEW));
            verify(mockService).confirm(new PasswordResetConfirmRequest(TOKEN, NEW));
            Method confirm = PasswordResetController.class.getMethod("confirm", PasswordResetConfirmRequest.class);
            assertThat(confirm.getReturnType()).isEqualTo(void.class);
            assertThat(confirm.getAnnotation(ResponseStatus.class).value()).isEqualTo(HttpStatus.NO_CONTENT);
        }

        @Test
        void endpointsUseTheApprovedPathsStatusesAndRateLimits() throws NoSuchMethodException {
            Method request = PasswordResetController.class.getMethod("request", PasswordResetRequest.class);
            assertThat(request.getAnnotation(PostMapping.class).value())
                    .containsExactly("/api/v1/auth/password-reset/request");
            assertThat(request.getAnnotation(ResponseStatus.class).value()).isEqualTo(HttpStatus.ACCEPTED);
            RateLimited requestLimits = request.getAnnotation(RateLimited.class);
            assertThat(requestLimits.total()).isEqualTo(RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL);
            assertThat(requestLimits.ip()).containsExactly(RateLimitPolicy.PASSWORD_RESET_REQUEST_IP);

            Method confirm = PasswordResetController.class.getMethod("confirm", PasswordResetConfirmRequest.class);
            assertThat(confirm.getAnnotation(PostMapping.class).value())
                    .containsExactly("/api/v1/auth/password-reset/confirm");
            RateLimited confirmLimits = confirm.getAnnotation(RateLimited.class);
            assertThat(confirmLimits.total()).isEqualTo(RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL);
            assertThat(confirmLimits.ip()).containsExactly(RateLimitPolicy.TOKEN_CONFIRM_IP);   // X5 인증 확인과 같은 버킷

            assertThat(SecurityConfig.PASSWORD_RESET_REQUEST_PATH).isEqualTo("/api/v1/auth/password-reset/request");
            assertThat(SecurityConfig.PASSWORD_RESET_CONFIRM_PATH).isEqualTo("/api/v1/auth/password-reset/confirm");
        }
    }

    // ================================================================== 링크 확인 (P7-11B)

    @Nested
    class Verification {

        @Test
        void aCandidateIsAcceptedWithOnlyTheReadOnlyLookup() {
            when(writer.hasCandidate(TOKEN)).thenReturn(true);

            service.verify(new PasswordResetVerificationRequest(TOKEN));

            verify(writer).hasCandidate(TOKEN);
            verifyNoMoreInteractions(writer);
            verifyNoInteractions(encoder, lockTimeout);   // 소비·해시 계산·잠금 없음
        }

        @Test
        void malformedAndUnknownTokensAreTheSameInvalidTokenWithoutSecrets() {
            when(writer.hasCandidate(TOKEN)).thenReturn(false);
            for (String raw : List.of(TOKEN, TOKEN.substring(1), "+" + TOKEN.substring(1), "x".repeat(256))) {
                ApiException e = catchThrowableOfType(ApiException.class, () -> service.verify(new PasswordResetVerificationRequest(raw)));
                assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
                assertThat(e.getMessage()).isEqualTo("링크가 만료되었거나 사용할 수 없습니다.");
                assertNoSecrets(e);
            }
            verify(writer).hasCandidate(TOKEN);           // 형식이 다르면 DB를 읽지 않는다
            verifyNoMoreInteractions(writer);
            verifyNoInteractions(encoder, lockTimeout);
        }

        @Test
        void lookupFailuresAreNotReportedAsAnInvalidLink() {
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test failure");
            when(writer.hasCandidate(TOKEN)).thenThrow(failure);
            assertThatThrownBy(() -> service.verify(new PasswordResetVerificationRequest(TOKEN))).isSameAs(failure);
        }

        @Test
        void theEndpointHasItsOwnPathAndRateLimitsAndTheRequestHidesTheToken() throws NoSuchMethodException {
            Method verify = PasswordResetController.class.getMethod("verify", PasswordResetVerificationRequest.class);
            assertThat(verify.getAnnotation(PostMapping.class).value()).containsExactly("/api/v1/auth/password-reset/verification");
            assertThat(verify.getReturnType()).isEqualTo(void.class);
            assertThat(verify.getAnnotation(ResponseStatus.class).value()).isEqualTo(HttpStatus.NO_CONTENT);
            RateLimited limits = verify.getAnnotation(RateLimited.class);
            assertThat(limits.total()).isEqualTo(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_TOTAL);
            assertThat(limits.ip()).containsExactly(RateLimitPolicy.PASSWORD_RESET_VERIFICATION_IP);
            assertThat(new PasswordResetVerificationRequest(TOKEN).toString()).doesNotContain(TOKEN);
        }
    }

    // ================================================================== 쓰기 트랜잭션

    @Nested
    class Writer {

        private static final long USER_ID = 42L;
        private static final String STORED_EMAIL = "X4-Unit@Example.com";
        private final Instant now = Instant.parse("2026-12-10T03:00:00.123456789Z");

        private final UserRepository users = mock(UserRepository.class);
        private final AccountTokenService accountTokens = mock(AccountTokenService.class);
        private final AccountLockTimeout writerLock = mock(AccountLockTimeout.class);
        private final AccountMailDispatcher dispatcher = mock(AccountMailDispatcher.class);
        private final PasswordResetMails mails = new PasswordResetMails(new AccountMailProperties(
                new AccountMailProperties.Mail("no-reply@soloproject.test", "smtp"),
                new AccountMailProperties.Frontend("http://localhost:5173")));
        private final PasswordResetWriter realWriter = new PasswordResetWriter(users, accountTokens, writerLock, dispatcher, mails,
                Clock.fixed(now, ZoneId.of("Asia/Seoul")));
        private final User user = mock(User.class);
        private final IssuedAccountToken issued = new IssuedAccountToken(7L, AccountTokenPurpose.PASSWORD_RESET, TOKEN,
                now.plus(Duration.ofMinutes(15)));

        Writer() {
            when(user.getId()).thenReturn(USER_ID);
            when(user.getEmail()).thenReturn(STORED_EMAIL);
        }

        private void existingUserWithIssued(int issuedInLastHour) {
            when(users.findByEmailIgnoringCase(EMAIL)).thenReturn(Optional.of(user));
            when(users.lockForAccountUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
            when(accountTokens.countIssuedWithin(USER_ID, AccountTokenPurpose.PASSWORD_RESET, Duration.ofHours(1)))
                    .thenReturn(issuedInLastHour);
            when(accountTokens.issue(USER_ID, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(issued);
        }

        // ---------------------------------------------------------------- 발급

        @Test
        void issueAppliesLockTimeoutFirstThenLooksUpLocksCountsIssuesAndRegistersTheMail() {
            existingUserWithIssued(2);

            realWriter.issue(EMAIL);

            InOrder order = inOrder(writerLock, users, accountTokens, dispatcher);
            order.verify(writerLock).apply();
            order.verify(users).findByEmailIgnoringCase(EMAIL);
            order.verify(users).lockForAccountUpdate(USER_ID);
            order.verify(accountTokens).countIssuedWithin(USER_ID, AccountTokenPurpose.PASSWORD_RESET, Duration.ofHours(1));
            order.verify(accountTokens).issue(USER_ID, AccountTokenPurpose.PASSWORD_RESET);
            ArgumentCaptor<AccountMail> mail = ArgumentCaptor.forClass(AccountMail.class);
            order.verify(dispatcher).sendAfterCommit(mail.capture());
            order.verifyNoMoreInteractions();
            assertThat(mail.getValue().to()).isEqualTo(STORED_EMAIL);   // 저장된 주소로 보낸다
            assertThat(mail.getValue().subject()).isEqualTo("[FinScope] 비밀번호 재설정 안내");
            assertThat(mail.getValue().body()).contains("http://localhost:5173/password-reset#token=" + TOKEN);
            assertThat(mail.getValue().logPurpose()).isEqualTo("PASSWORD_RESET");
            assertThat(mail.getValue().tokenId()).isEqualTo(7L);
            verify(accountTokens, never()).issue(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION));
            verify(users, never()).incrementTokenVersion(anyLong());
            verify(users, never()).incrementLedgerVersion(anyLong());
            verify(users, never()).incrementAnalysisVersion(anyLong());
        }

        @Test
        void unknownEmailWritesNothingAndSendsNothing() {
            when(users.findByEmailIgnoringCase(EMAIL)).thenReturn(Optional.empty());

            realWriter.issue(EMAIL);

            verify(writerLock).apply();
            verify(users, never()).lockForAccountUpdate(anyLong());
            verifyNoInteractions(accountTokens, dispatcher);
        }

        @Test
        void userDeletedBeforeTheLockWritesNothing() {
            when(users.findByEmailIgnoringCase(EMAIL)).thenReturn(Optional.of(user));
            when(users.lockForAccountUpdate(USER_ID)).thenReturn(Optional.empty());

            realWriter.issue(EMAIL);

            verifyNoInteractions(accountTokens, dispatcher);
        }

        @Test
        void accountLimitReachedKeepsExistingTokensAndSendsNothing() {
            for (int count : new int[] {3, 4}) {
                existingUserWithIssued(count);
                realWriter.issue(EMAIL);
            }
            verify(accountTokens, never()).issue(anyLong(), any());
            verify(accountTokens, never()).revokeUnused(anyLong(), any());   // 기존 유효 토큰을 폐기하지 않는다
            verifyNoInteractions(dispatcher);
            assertThat(PasswordResetWriter.ACCOUNT_ISSUE_LIMIT).isEqualTo(3);
            assertThat(PasswordResetWriter.ACCOUNT_ISSUE_WINDOW).isEqualTo(Duration.ofHours(1));
        }

        @Test
        void issueFailurePropagatesWithoutRegisteringMail() {
            existingUserWithIssued(0);
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test insert failure");
            when(accountTokens.issue(USER_ID, AccountTokenPurpose.PASSWORD_RESET)).thenThrow(failure);

            assertThatThrownBy(() -> realWriter.issue(EMAIL)).isSameAs(failure);
            verifyNoInteractions(dispatcher);
        }

        @Test
        void lockTimeoutSetupFailurePreventsEverythingElse() {
            doThrow(new IllegalStateException("AccountLockTimeout.apply must be called inside a transaction")).when(writerLock).apply();

            assertThatThrownBy(() -> realWriter.issue(EMAIL)).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(users, accountTokens, dispatcher);
        }

        // ---------------------------------------------------------------- 확인

        private void validTokenFor(long userId) {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.of(userId));
            when(users.lockForAccountUpdate(userId)).thenReturn(Optional.of(userId));
            when(accountTokens.consume(userId, TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.of(7L));
            when(users.resetPassword(eq(userId), eq(NEW_HASH), any())).thenReturn(1);
            when(users.findEmail(userId)).thenReturn(Optional.of(STORED_EMAIL));
        }

        @Test
        void confirmLocksUsersBeforeConsumingThenUpdatesRevokesAndRegistersTheNotice() {
            validTokenFor(USER_ID);

            realWriter.confirm(TOKEN, NEW_HASH);

            InOrder order = inOrder(writerLock, accountTokens, users, dispatcher);
            order.verify(writerLock).apply();
            order.verify(accountTokens).findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET);
            order.verify(users).lockForAccountUpdate(USER_ID);
            order.verify(accountTokens).consume(USER_ID, TOKEN, AccountTokenPurpose.PASSWORD_RESET);
            order.verify(users).resetPassword(USER_ID, NEW_HASH, now.truncatedTo(ChronoUnit.MICROS));
            order.verify(accountTokens).revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET);
            order.verify(users).findEmail(USER_ID);
            ArgumentCaptor<AccountMail> mail = ArgumentCaptor.forClass(AccountMail.class);
            order.verify(dispatcher).sendAfterCommit(mail.capture());
            order.verifyNoMoreInteractions();
            assertThat(mail.getValue().to()).isEqualTo(STORED_EMAIL);
            assertThat(mail.getValue().subject()).isEqualTo("[FinScope] 비밀번호가 변경되었습니다");
            assertThat(mail.getValue().logPurpose()).isEqualTo("RESET_SUCCESS_NOTICE");
            assertThat(mail.getValue().tokenId()).isNull();
            assertThat(mail.getValue().body()).doesNotContain(TOKEN, NEW, NEW_HASH, "http", "#token=");
            // 버전은 해시 UPDATE 문장 안에서만 올리고, X3 조건부 UPDATE·이메일 인증 토큰·분석 버전은 쓰지 않는다
            verify(users, never()).updatePasswordIfUnchanged(anyLong(), anyString(), anyString());
            verify(users, never()).findPasswordHash(anyLong());
            verify(users, never()).incrementTokenVersion(anyLong());
            verify(users, never()).incrementLedgerVersion(anyLong());
            verify(users, never()).incrementAnalysisVersion(anyLong());
            verify(accountTokens, never()).revokeUnused(anyLong(), eq(AccountTokenPurpose.EMAIL_VERIFICATION));
            verify(accountTokens, never()).consume(anyLong(), anyString(), eq(AccountTokenPurpose.EMAIL_VERIFICATION));
        }

        @Test
        void noCandidateInsideTheTransactionIsInvalidBeforeLocking() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.empty());

            ApiException e = catchThrowableOfType(ApiException.class, () -> realWriter.confirm(TOKEN, NEW_HASH));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
            verify(users, never()).lockForAccountUpdate(anyLong());
            verifyNoInteractions(dispatcher);
            assertNoSecrets(e);
        }

        @Test
        void deletedUserIsInvalidWithoutConsuming() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.of(USER_ID));
            when(users.lockForAccountUpdate(USER_ID)).thenReturn(Optional.empty());

            ApiException e = catchThrowableOfType(ApiException.class, () -> realWriter.confirm(TOKEN, NEW_HASH));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
            verify(accountTokens, never()).consume(anyLong(), anyString(), any());
            verify(users, never()).resetPassword(anyLong(), anyString(), any());
            verifyNoInteractions(dispatcher);
        }

        @Test
        void failedConditionalConsumeIsInvalidAndChangesNothingElse() {
            validTokenFor(USER_ID);
            when(accountTokens.consume(USER_ID, TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.empty());

            ApiException e = catchThrowableOfType(ApiException.class, () -> realWriter.confirm(TOKEN, NEW_HASH));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
            verify(users, never()).resetPassword(anyLong(), anyString(), any());
            verify(accountTokens, never()).revokeUnused(anyLong(), any());
            verifyNoInteractions(dispatcher);
        }

        @Test
        void unexpectedUpdateRowCountFailsWithoutRevokingOrMail() {
            for (int rows : new int[] {0, 2}) {
                validTokenFor(USER_ID);
                when(users.resetPassword(eq(USER_ID), eq(NEW_HASH), any())).thenReturn(rows);
                IllegalStateException e = catchThrowableOfType(IllegalStateException.class,
                        () -> realWriter.confirm(TOKEN, NEW_HASH));
                assertThat(e).as("rows=" + rows).isNotNull();
                assertNoSecrets(e);
            }
            verify(accountTokens, never()).revokeUnused(anyLong(), any());
            verifyNoInteractions(dispatcher);
        }

        @Test
        void revokeFailurePropagatesSoTheConsumeAndUpdateRollBack() {
            validTokenFor(USER_ID);
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test revoke failure");
            when(accountTokens.revokeUnused(USER_ID, AccountTokenPurpose.PASSWORD_RESET)).thenThrow(failure);

            assertThatThrownBy(() -> realWriter.confirm(TOKEN, NEW_HASH)).isSameAs(failure);
            verifyNoInteractions(dispatcher);
        }

        @Test
        void updateFailurePropagates() {
            validTokenFor(USER_ID);
            DataAccessResourceFailureException failure = new DataAccessResourceFailureException("unit-test update failure");
            when(users.resetPassword(eq(USER_ID), eq(NEW_HASH), any())).thenThrow(failure);

            assertThatThrownBy(() -> realWriter.confirm(TOKEN, NEW_HASH)).isSameAs(failure);
            verify(accountTokens, never()).revokeUnused(anyLong(), any());
            verifyNoInteractions(dispatcher);
        }

        @Test
        void mailRegistrationFailurePropagatesSoNothingCommits() {
            validTokenFor(USER_ID);
            IllegalStateException failure = new IllegalStateException("unit-test no synchronization");
            doThrow(failure).when(dispatcher).sendAfterCommit(any());

            assertThatThrownBy(() -> realWriter.confirm(TOKEN, NEW_HASH)).isSameAs(failure);
        }

        @Test
        void hasCandidateUsesTheNonLockingLookupForPasswordResetOnly() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.of(USER_ID));
            assertThat(realWriter.hasCandidate(TOKEN)).isTrue();
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.PASSWORD_RESET)).thenReturn(Optional.empty());
            assertThat(realWriter.hasCandidate(TOKEN)).isFalse();
            verify(accountTokens, never()).findCandidateUserId(anyString(), eq(AccountTokenPurpose.EMAIL_VERIFICATION));
            verifyNoInteractions(users, writerLock, dispatcher);
        }

        @Test
        void transactionBoundaries() throws NoSuchMethodException {
            assertThat(PasswordResetWriter.class.getMethod("issue", String.class).isAnnotationPresent(Transactional.class)).isTrue();
            assertThat(PasswordResetWriter.class.getMethod("confirm", String.class, String.class)
                    .isAnnotationPresent(Transactional.class)).isTrue();
            assertThat(PasswordResetWriter.class.getMethod("hasCandidate", String.class).getAnnotation(Transactional.class).readOnly())
                    .isTrue();
            // 오케스트레이션은 트랜잭션을 열지 않는다(BCrypt는 트랜잭션 밖)
            assertThat(PasswordResetService.class.isAnnotationPresent(Transactional.class)).isFalse();
            for (Method m : PasswordResetService.class.getDeclaredMethods()) {
                assertThat(m.isAnnotationPresent(Transactional.class)).as(m.getName()).isFalse();
            }
        }
    }

    // ================================================================== 계정 발급 건수

    @Nested
    class CountIssuedWithin {

        private final AccountTokenRepository tokens = mock(AccountTokenRepository.class);
        private final Instant now = Instant.parse("2026-12-10T03:00:00.123456789Z");
        private final AccountTokenService accountTokens =
                new AccountTokenService(tokens, null, Clock.fixed(now, ZoneId.of("Asia/Seoul")));

        @Test
        void rejectsCallsOutsideATransaction() {
            assertThatThrownBy(() -> accountTokens.countIssuedWithin(42L, AccountTokenPurpose.PASSWORD_RESET, Duration.ofHours(1)))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(tokens);
        }

        @Test
        void countsStrictlyAfterNowMinusTheWindowWithTheAppClockAtMicrosecondPrecision() {
            when(tokens.countCreatedAfter(eq(42L), eq(AccountTokenPurpose.PASSWORD_RESET), any())).thenReturn(3);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                assertThat(accountTokens.countIssuedWithin(42L, AccountTokenPurpose.PASSWORD_RESET, Duration.ofHours(1))).isEqualTo(3);
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
            verify(tokens).countCreatedAfter(42L, AccountTokenPurpose.PASSWORD_RESET,
                    now.truncatedTo(ChronoUnit.MICROS).minus(Duration.ofHours(1)));
        }

        @Test
        void requiresTheCallersTransaction() throws NoSuchMethodException {
            Method m = AccountTokenService.class.getMethod("countIssuedWithin", long.class, AccountTokenPurpose.class, Duration.class);
            assertThat(m.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.MANDATORY);
        }
    }
}
