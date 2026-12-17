package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.soloproject.backend.account.AccountTokenCodec;
import com.soloproject.backend.account.AccountTokenPurpose;
import com.soloproject.backend.account.AccountTokenRepository;
import com.soloproject.backend.account.AccountTokenService;
import com.soloproject.backend.account.IssuedAccountToken;
import com.soloproject.backend.auth.dto.EmailVerificationAcceptedResponse;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimited;
import com.soloproject.backend.global.security.JwtTokenService;
import com.soloproject.backend.mail.AccountMail;
import com.soloproject.backend.mail.AccountMailDispatcher;
import com.soloproject.backend.mail.AccountMailProperties;
import com.soloproject.backend.user.AuthUserState;
import com.soloproject.backend.user.User;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PX X5, SPEC §10.2·§10.3·§10.4 R12, API §9.2, 2026-12-11 결정 1~7): Spring 컨텍스트·DB·SMTP 없이 Mockito 목과 고정 {@link Clock}으로
 * <ul>
 *   <li>{@link EmailVerificationWriter#evaluate}({@link Limits}): 60초 간격(정확히 60초 통과)·최근 1시간 3건, 다음 발급 가능 시각은 걸린 제한의 해제
 *       시각 중 늦은 것(1시간 해제 = 3번째 최근 발급 + 1h), Retry-After 올림·최소 1, 두 제한이면 1시간 종류 우선</li>
 *   <li>{@link EmailVerificationWriter}({@link Writer}): 재요청 lock_timeout → users 잠금 → 인증 상태 → 한도 → 발급 → 메일 순서, 이미 인증이면 한도·
 *       토큰·메일 없음, 한도 초과는 기존 토큰 무변경. 확인 lock_timeout → 후보 → 잠금 → 소비 → 인증 시각 순서와 단계별 실패. 회원가입 발급은
 *       lock_timeout 없이 자기 행 잠금 → 발급 → 메일. token_version을 건드리지 않음</li>
 *   <li>{@link EmailVerificationService}({@link Service}): 202·204·429 분기, 55P03 503을 흡수하지 않음, 형식이 틀린 토큰은 DB 없이 INVALID_TOKEN</li>
 *   <li>{@link EmailVerificationController}({@link Controller}): 202 본문·204 본문 없음, 경로·요청 제한 정책(확인 IP는 X4와 같은 버킷)</li>
 *   <li>{@link AuthService#signup}({@link Signup}): 사용자 생성 뒤 같은 트랜잭션에서 최초 토큰 발급, 중복 409 확정 문구·발급 없음</li>
 * </ul>
 * 실제 PostgreSQL 잠금·경쟁·롤백·메일 캡처는 {@code EmailVerification*IntegrationTest}에서 확인한다(이번 단계에서는 작성만).
 */
class EmailVerificationServiceUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    private static final String EMAIL = "x5-unit@example.com";
    private static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE";   // 43자 Base64URL
    private static final long USER = 7L;

    // ================================================================== 사용자별 발급 제한 계산

    @Nested
    class Limits {

        private EmailVerificationWriter.LimitDecision eval(Instant... recentDesc) {
            return EmailVerificationWriter.evaluate(List.of(recentDesc), NOW);
        }

        @Test
        void noRecentIssueIsAllowed() {
            assertThat(eval().allowed()).isTrue();
        }

        @Test
        void exactlySixtySecondsLaterIsAllowedAndFiftyNineIsNot() {
            assertThat(eval(NOW.minusSeconds(60)).allowed()).isTrue();
            EmailVerificationWriter.LimitDecision d = eval(NOW.minusSeconds(59));
            assertThat(d.limit()).isEqualTo(EmailVerificationWriter.LimitKind.INTERVAL);
            assertThat(d.retryAfterSeconds()).isEqualTo(1);
        }

        @Test
        void intervalRetryAfterIsTheRemainingSecondsRoundedUp() {
            assertThat(eval(NOW.minusSeconds(30)).retryAfterSeconds()).isEqualTo(30);
            assertThat(eval(NOW.minusMillis(59_500)).retryAfterSeconds()).isEqualTo(1);            // 0.5초 → 1
            assertThat(eval(NOW.minusSeconds(10).minusNanos(1_000)).retryAfterSeconds()).isEqualTo(50);   // 49.999999초 → 50
            assertThat(eval(NOW).retryAfterSeconds()).isEqualTo(60);                               // 방금 발급(회원가입 직후)
        }

        @Test
        void twoIssuesInTheLastHourAreAllowedAfterTheInterval() {
            assertThat(eval(NOW.minusSeconds(120), NOW.minusSeconds(1800)).allowed()).isTrue();
        }

        @Test
        void threeIssuesInTheLastHourAreLimitedUntilTheThirdNewestTurnsOneHourOld() {
            EmailVerificationWriter.LimitDecision d = eval(NOW.minus(Duration.ofMinutes(10)), NOW.minus(Duration.ofMinutes(20)),
                    NOW.minus(Duration.ofMinutes(50)));
            assertThat(d.limit()).isEqualTo(EmailVerificationWriter.LimitKind.HOURLY);
            assertThat(d.retryAfterSeconds()).isEqualTo(600);   // 50분 전 발급 + 1h = 10분 뒤 (마지막 발급 + 1h가 아님)
        }

        @Test
        void bothLimitsPreferTheHourlyKindAndWaitForTheLaterRelease() {
            EmailVerificationWriter.LimitDecision d = eval(NOW.minusSeconds(30), NOW.minus(Duration.ofMinutes(20)),
                    NOW.minus(Duration.ofMinutes(40)));
            assertThat(d.limit()).isEqualTo(EmailVerificationWriter.LimitKind.HOURLY);
            assertThat(d.retryAfterSeconds()).isEqualTo(1200);   // max(30초, 20분)
        }

        @Test
        void whenTheIntervalReleaseIsLaterItIsUsedButTheKindStaysHourly() {
            EmailVerificationWriter.LimitDecision d = eval(NOW.minusSeconds(10), NOW.minusSeconds(20),
                    NOW.minus(Duration.ofMinutes(59)).minusSeconds(55));
            assertThat(d.limit()).isEqualTo(EmailVerificationWriter.LimitKind.HOURLY);
            assertThat(d.retryAfterSeconds()).isEqualTo(50);     // max(50초, 5초)
        }

        @Test
        void retryAfterIsAtLeastOneSecond() {
            assertThat(EmailVerificationWriter.retryAfterSeconds(NOW, NOW)).isEqualTo(1);
            assertThat(EmailVerificationWriter.retryAfterSeconds(NOW, NOW.minusSeconds(5))).isEqualTo(1);
            assertThat(EmailVerificationWriter.retryAfterSeconds(NOW, NOW.plusNanos(1))).isEqualTo(1);
            assertThat(EmailVerificationWriter.retryAfterSeconds(NOW, NOW.plusSeconds(3600))).isEqualTo(3600);
        }

        @Test
        void theConfirmedLimitsAreSixtySecondsAndThreePerHour() {
            assertThat(EmailVerificationWriter.ISSUE_INTERVAL).isEqualTo(Duration.ofSeconds(60));
            assertThat(EmailVerificationWriter.HOURLY_ISSUE_LIMIT).isEqualTo(3);
            assertThat(EmailVerificationWriter.HOURLY_WINDOW).isEqualTo(Duration.ofHours(1));
        }

        @Test
        void theLimitKindSelectsTheConfirmedGuidance() {
            assertThat(EmailVerificationService.limitMessage(EmailVerificationWriter.LimitKind.INTERVAL))
                    .isEqualTo("1분 후 다시 요청해 주세요.");
            assertThat(EmailVerificationService.limitMessage(EmailVerificationWriter.LimitKind.HOURLY))
                    .isEqualTo("1시간 이후 다시 요청해 주세요.");
        }
    }

    // ================================================================== 쓰기 트랜잭션

    @Nested
    class Writer {

        private final UserRepository users = mock(UserRepository.class);
        private final AccountTokenService accountTokens = mock(AccountTokenService.class);
        private final AccountTokenRepository tokenRows = mock(AccountTokenRepository.class);
        private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
        private final AccountMailDispatcher dispatcher = mock(AccountMailDispatcher.class);
        private final EmailVerificationMails mails = new EmailVerificationMails(new AccountMailProperties(
                new AccountMailProperties.Mail("no-reply@soloproject.test", "smtp"),
                new AccountMailProperties.Frontend("http://localhost:5173")));
        private final EmailVerificationWriter writer = new EmailVerificationWriter(users, accountTokens, tokenRows, lockTimeout,
                dispatcher, mails, Clock.fixed(NOW, ZoneOffset.UTC));
        private final IssuedAccountToken issued = new IssuedAccountToken(31L, AccountTokenPurpose.EMAIL_VERIFICATION, TOKEN,
                NOW.plus(Duration.ofHours(24)));

        private void unverifiedUser() {
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(users.findAuthState(USER)).thenReturn(Optional.of(new AuthUserState(USER, "ROLE_USER", 4L, null)));
            when(users.findEmail(USER)).thenReturn(Optional.of(EMAIL));
        }

        @Test
        void resendLocksChecksStateAndLimitThenIssuesAndRegistersTheMail() {
            unverifiedUser();
            when(tokenRows.createdAtAfter(USER, AccountTokenPurpose.EMAIL_VERIFICATION, NOW.minus(Duration.ofHours(1))))
                    .thenReturn(List.of(NOW.minusSeconds(60)));
            when(accountTokens.issue(USER, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(issued);

            EmailVerificationWriter.ResendResult r = writer.resend(USER);

            assertThat(r.status()).isEqualTo(EmailVerificationWriter.ResendResult.Status.ISSUED);
            InOrder order = inOrder(lockTimeout, users, tokenRows, accountTokens, dispatcher);
            order.verify(lockTimeout).apply();
            order.verify(users).lockForAccountUpdate(USER);
            order.verify(users).findAuthState(USER);
            order.verify(tokenRows).createdAtAfter(USER, AccountTokenPurpose.EMAIL_VERIFICATION, NOW.minus(Duration.ofHours(1)));
            order.verify(accountTokens).issue(USER, AccountTokenPurpose.EMAIL_VERIFICATION);   // 기존 활성 토큰 폐기 + INSERT
            ArgumentCaptor<AccountMail> mail = ArgumentCaptor.forClass(AccountMail.class);
            order.verify(dispatcher).sendAfterCommit(mail.capture());
            assertThat(mail.getValue().to()).isEqualTo(EMAIL);
            assertThat(mail.getValue().subject()).isEqualTo(EmailVerificationMails.SUBJECT);
            assertThat(mail.getValue().tokenId()).isEqualTo(31L);
            verify(users, never()).incrementTokenVersion(anyLong());
            verify(accountTokens, never()).issue(anyLong(), eq(AccountTokenPurpose.PASSWORD_RESET));
        }

        @Test
        void anAlreadyVerifiedUserGetsNoLimitCheckTokenOrMail() {
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(users.findAuthState(USER)).thenReturn(Optional.of(new AuthUserState(USER, "ROLE_USER", 0L, NOW.minusSeconds(5))));

            EmailVerificationWriter.ResendResult r = writer.resend(USER);

            assertThat(r.status()).isEqualTo(EmailVerificationWriter.ResendResult.Status.ALREADY_VERIFIED);
            verify(lockTimeout).apply();
            verifyNoInteractions(tokenRows, accountTokens, dispatcher);
        }

        @Test
        void aLimitedResendKeepsTheExistingTokenAndSendsNothing() {
            unverifiedUser();
            when(tokenRows.createdAtAfter(eq(USER), eq(AccountTokenPurpose.EMAIL_VERIFICATION), any()))
                    .thenReturn(List.of(NOW.minusSeconds(20)));

            EmailVerificationWriter.ResendResult r = writer.resend(USER);

            assertThat(r.status()).isEqualTo(EmailVerificationWriter.ResendResult.Status.LIMITED);
            assertThat(r.limit()).isEqualTo(EmailVerificationWriter.LimitKind.INTERVAL);
            assertThat(r.retryAfterSeconds()).isEqualTo(40);
            verifyNoInteractions(accountTokens, dispatcher);   // 폐기·발급·메일 없음
        }

        @Test
        void aUserDeletedBeforeTheLockIsUnauthorized() {
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.empty());

            ApiException e = catchThrowableOfType(ApiException.class, () -> writer.resend(USER));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);
            verifyNoInteractions(tokenRows, accountTokens, dispatcher);
        }

        @Test
        void confirmLocksTheCandidateUserConsumesAndKeepsAnExistingVerificationTime() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.of(USER));
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(accountTokens.consume(USER, TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.of(31L));
            when(users.markEmailVerified(USER, NOW)).thenReturn(1);

            writer.confirm(TOKEN);

            InOrder order = inOrder(lockTimeout, accountTokens, users);
            order.verify(lockTimeout).apply();
            order.verify(accountTokens).findCandidateUserId(TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION);
            order.verify(users).lockForAccountUpdate(USER);
            order.verify(accountTokens).consume(USER, TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION);
            order.verify(users).markEmailVerified(USER, NOW);    // COALESCE: 이미 있는 시각은 그대로 (SQL)
            verify(users, never()).incrementTokenVersion(anyLong());
            verify(users, never()).resetPassword(anyLong(), anyString(), any());
            verify(accountTokens, never()).revokeUnused(anyLong(), any());
            verifyNoInteractions(dispatcher, tokenRows);         // 인증 완료 메일 없음
        }

        @Test
        void confirmFailuresAreTheSameInvalidTokenAndStopEarly() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.empty());
            assertThat(catchThrowableOfType(ApiException.class, () -> writer.confirm(TOKEN)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_TOKEN);
            verify(users, never()).lockForAccountUpdate(anyLong());

            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.of(USER));
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.empty());
            assertThat(catchThrowableOfType(ApiException.class, () -> writer.confirm(TOKEN)).errorCode())
                    .isEqualTo(ErrorCode.INVALID_TOKEN);
            verify(accountTokens, never()).consume(anyLong(), anyString(), any());

            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(accountTokens.consume(USER, TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.empty());
            ApiException e = catchThrowableOfType(ApiException.class, () -> writer.confirm(TOKEN));
            assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
            assertThat(e.getMessage()).isEqualTo("유효하지 않거나 만료된 인증 토큰입니다.").doesNotContain(TOKEN);
            verify(users, never()).markEmailVerified(anyLong(), any());
        }

        @Test
        void anUnexpectedUserUpdateCountFailsSoTheConsumeRollsBack() {
            when(accountTokens.findCandidateUserId(TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.of(USER));
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(accountTokens.consume(USER, TOKEN, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(Optional.of(31L));
            when(users.markEmailVerified(USER, NOW)).thenReturn(0);

            assertThatThrownBy(() -> writer.confirm(TOKEN)).isInstanceOf(IllegalStateException.class).hasMessageNotContaining(TOKEN);
        }

        @Test
        void signupIssueLocksTheNewRowWithoutLockTimeoutThenIssuesAndRegistersTheMail() {
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.of(USER));
            when(accountTokens.issue(USER, AccountTokenPurpose.EMAIL_VERIFICATION)).thenReturn(issued);

            writer.issueAtSignup(USER, EMAIL);

            InOrder order = inOrder(users, accountTokens, dispatcher);
            order.verify(users).lockForAccountUpdate(USER);
            order.verify(accountTokens).issue(USER, AccountTokenPurpose.EMAIL_VERIFICATION);
            order.verify(dispatcher).sendAfterCommit(any(AccountMail.class));
            verifyNoInteractions(lockTimeout, tokenRows);       // 회원가입에는 lock_timeout·재요청 한도를 두지 않는다(결정 3·5)
        }

        @Test
        void signupIssueFailsClosedWhenItsOwnRowIsMissing() {
            when(users.lockForAccountUpdate(USER)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> writer.issueAtSignup(USER, EMAIL)).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(accountTokens, dispatcher);
        }

        @Test
        void transactionBoundariesAreDeclared() throws NoSuchMethodException {
            assertThat(EmailVerificationWriter.class.getMethod("issueAtSignup", long.class, String.class)
                    .getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.MANDATORY);
            assertThat(EmailVerificationWriter.class.getMethod("resend", long.class).getAnnotation(Transactional.class)).isNotNull();
            assertThat(EmailVerificationWriter.class.getMethod("confirm", String.class).getAnnotation(Transactional.class)).isNotNull();
        }
    }

    // ================================================================== 오케스트레이션

    @Nested
    class Service {

        private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
        private final EmailVerificationWriter writer = mock(EmailVerificationWriter.class);
        private final EmailVerificationService service = new EmailVerificationService(lockTimeout, writer);

        Service() {
            // 실제 AccountLockTimeout.run·runVoid처럼 넘겨받은 작업을 실행한다(55P03 변환 자체는 AccountLockTimeoutUnitTest가 확인)
            doAnswer(inv -> inv.<Supplier<?>>getArgument(1).get()).when(lockTimeout).run(anyString(), any());
            doAnswer(inv -> {
                inv.<Runnable>getArgument(1).run();
                return null;
            }).when(lockTimeout).runVoid(anyString(), any());
        }

        @Test
        void issuedIsTrueAndAlreadyVerifiedIsFalse() {
            when(writer.resend(USER)).thenReturn(EmailVerificationWriter.ResendResult.ISSUED);
            assertThat(service.request(USER)).isTrue();
            when(writer.resend(USER)).thenReturn(EmailVerificationWriter.ResendResult.ALREADY_VERIFIED);
            assertThat(service.request(USER)).isFalse();
            verify(lockTimeout, org.mockito.Mockito.times(2)).run(eq(EmailVerificationService.REQUEST_OPERATION), any());
        }

        @Test
        void aLimitedResendIs429WithTheActualRetryAfter() {
            when(writer.resend(USER)).thenReturn(new EmailVerificationWriter.ResendResult(
                    EmailVerificationWriter.ResendResult.Status.LIMITED, EmailVerificationWriter.LimitKind.HOURLY, 1234));

            ApiException e = catchThrowableOfType(ApiException.class, () -> service.request(USER));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
            assertThat(e.errorCode().status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(e.retryAfterSeconds()).isEqualTo(1234L);   // 60·3600으로 고정하지 않는다
            assertThat(e.getMessage()).isEqualTo("1시간 이후 다시 요청해 주세요.");
        }

        @Test
        void anIntervalLimitedResendIs429WithTheOneMinuteGuidance() {
            when(writer.resend(USER)).thenReturn(new EmailVerificationWriter.ResendResult(
                    EmailVerificationWriter.ResendResult.Status.LIMITED, EmailVerificationWriter.LimitKind.INTERVAL, 37));

            ApiException e = catchThrowableOfType(ApiException.class, () -> service.request(USER));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
            assertThat(e.retryAfterSeconds()).isEqualTo(37L);
            assertThat(e.getMessage()).isEqualTo("1분 후 다시 요청해 주세요.");
        }

        @Test
        void bothLimitsEndToEndUseTheHourlyGuidanceAndTheLaterRelease() {
            // 실제 evaluate 결과(두 제한 모두, 간격 해제가 더 늦음)를 그대로 429로 바꾼다
            EmailVerificationWriter.LimitDecision d = EmailVerificationWriter.evaluate(List.of(NOW.minusSeconds(10),
                    NOW.minusSeconds(20), NOW.minus(Duration.ofMinutes(59)).minusSeconds(55)), NOW);
            when(writer.resend(USER)).thenReturn(new EmailVerificationWriter.ResendResult(
                    EmailVerificationWriter.ResendResult.Status.LIMITED, d.limit(), d.retryAfterSeconds()));

            ApiException e = catchThrowableOfType(ApiException.class, () -> service.request(USER));

            assertThat(e.getMessage()).isEqualTo("1시간 이후 다시 요청해 주세요.");
            assertThat(e.retryAfterSeconds()).isEqualTo(50L);
        }

        @Test
        void resourceBusyIsNotAbsorbed() {
            ApiException busy = ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, AccountLockTimeout.TIMEOUT_SECONDS);
            doThrow(busy).when(lockTimeout).run(eq(EmailVerificationService.REQUEST_OPERATION), any());
            assertThatThrownBy(() -> service.request(USER)).isSameAs(busy);

            doThrow(busy).when(lockTimeout).runVoid(eq(EmailVerificationService.CONFIRM_OPERATION), any());
            assertThatThrownBy(() -> service.confirm(new EmailVerificationConfirmRequest(TOKEN))).isSameAs(busy);
        }

        @Test
        void confirmPassesTheTokenAsIsInsideTheLockTimeoutWrapper() {
            service.confirm(new EmailVerificationConfirmRequest(TOKEN));
            InOrder order = inOrder(lockTimeout, writer);
            order.verify(lockTimeout).runVoid(eq(EmailVerificationService.CONFIRM_OPERATION), any());
            order.verify(writer).confirm(TOKEN);
        }

        @Test
        void malformedTokensAreInvalidWithoutTheDatabase() {
            for (String raw : List.of("a", TOKEN.substring(1), TOKEN + "A", "+" + TOKEN.substring(1), "=" + TOKEN.substring(1),
                    " " + TOKEN.substring(1), "가" + TOKEN.substring(1), "x".repeat(256))) {
                ApiException e = catchThrowableOfType(ApiException.class, () -> service.confirm(new EmailVerificationConfirmRequest(raw)));
                assertThat(e).as(raw).isNotNull();
                assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_TOKEN);
                assertThat(String.valueOf(e.getMessage())).doesNotContain(raw);
            }
            verifyNoInteractions(writer, lockTimeout);
        }

        @Test
        void theFormatRuleIsTheSameAsX4() {
            AccountTokenCodec codec = new AccountTokenCodec();
            for (int i = 0; i < 200; i++) {
                assertThat(EmailVerificationService.isIssuableFormat(codec.newRawToken())).isTrue();
            }
            for (String raw : java.util.Arrays.asList(null, "", "a", TOKEN, TOKEN + "A", "+" + TOKEN.substring(1),
                    "/" + TOKEN.substring(1), "." + TOKEN.substring(1), TOKEN.substring(1) + " ")) {
                assertThat(EmailVerificationService.isIssuableFormat(raw)).as(String.valueOf(raw))
                        .isEqualTo(PasswordResetService.isIssuableFormat(raw));
            }
        }
    }

    // ================================================================== ApiException 문구 + Retry-After 생성 경로 (A안)

    @Nested
    class RetryAfterWithMessage {

        private final com.soloproject.backend.global.exception.GlobalExceptionHandler handler =
                new com.soloproject.backend.global.exception.GlobalExceptionHandler(new com.soloproject.backend.global.error.ErrorResponseFactory(
                        Clock.fixed(NOW, ZoneOffset.UTC)));

        private org.springframework.mock.web.MockHttpServletRequest request() {
            org.springframework.mock.web.MockHttpServletRequest r =
                    new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/auth/email-verification/request");
            r.setAttribute(com.soloproject.backend.global.web.RequestIdFilter.ATTRIBUTE, "trace-x5-429");
            return r;
        }

        @Test
        void theCustomMessageAndRetryAfterReachTheResponseWithTheSameCodeAndStatus() {
            ResponseEntity<com.soloproject.backend.global.error.ErrorResponse> r = handler.handleApi(
                    ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, "1분 후 다시 요청해 주세요.", 42), request());
            assertThat(r.getStatusCode().value()).isEqualTo(429);
            assertThat(r.getBody().code()).isEqualTo("TOO_MANY_REQUESTS");
            assertThat(r.getBody().message()).isEqualTo("1분 후 다시 요청해 주세요.");
            assertThat(r.getBody().errors()).isNull();
            assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("42");
        }

        @Test
        void theExistingFactoryKeepsTheDefaultMessage() {
            ApiException limited = ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, 60);
            assertThat(limited.getMessage()).isEqualTo("시도 횟수가 너무 많습니다. 잠시 후 다시 시도해 주세요.");
            assertThat(limited.getMessage()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS.defaultMessage());
            assertThat(limited.retryAfterSeconds()).isEqualTo(60L);
            ApiException busy = ApiException.withRetryAfter(ErrorCode.RESOURCE_BUSY, AccountLockTimeout.TIMEOUT_SECONDS);
            assertThat(busy.getMessage()).isEqualTo(ErrorCode.RESOURCE_BUSY.defaultMessage());
            assertThat(busy.errorCode().status().value()).isEqualTo(503);
            assertThat(new ApiException(ErrorCode.TOO_MANY_REQUESTS).retryAfterSeconds()).isNull();
        }

        @Test
        void invalidArgumentsAreRejected() {
            assertThatThrownBy(() -> ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, "1분 후 다시 요청해 주세요.", -1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, " ", 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, null, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, -1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ================================================================== 컨트롤러

    @Nested
    class Controller {

        private final EmailVerificationService mockService = mock(EmailVerificationService.class);
        private final EmailVerificationController controller = new EmailVerificationController(mockService);

        private Jwt jwt() {
            return Jwt.withTokenValue("unit").header("alg", "HS256").subject(Long.toString(USER)).claim("ver", 0L).build();
        }

        @Test
        void requestIs202WithTheConfirmedBodyOr204WithoutBody() {
            when(mockService.request(USER)).thenReturn(true);
            ResponseEntity<EmailVerificationAcceptedResponse> accepted = controller.request(jwt());
            assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(accepted.getBody()).isEqualTo(EmailVerificationAcceptedResponse.ACCEPTED);

            when(mockService.request(USER)).thenReturn(false);
            ResponseEntity<EmailVerificationAcceptedResponse> already = controller.request(jwt());
            assertThat(already.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(already.getBody()).isNull();
        }

        @Test
        void confirmDelegatesAndHasNoBody() throws NoSuchMethodException {
            controller.confirm(new EmailVerificationConfirmRequest(TOKEN));
            verify(mockService).confirm(new EmailVerificationConfirmRequest(TOKEN));
            Method confirm = EmailVerificationController.class.getMethod("confirm", EmailVerificationConfirmRequest.class);
            assertThat(confirm.getReturnType()).isEqualTo(void.class);
            assertThat(confirm.getAnnotation(ResponseStatus.class).value()).isEqualTo(HttpStatus.NO_CONTENT);
        }

        @Test
        void endpointsUseTheApprovedPathsAndRateLimitsAndShareTheConfirmIpBucketWithX4() throws NoSuchMethodException {
            Method request = EmailVerificationController.class.getMethod("request", Jwt.class);
            assertThat(request.getAnnotation(PostMapping.class).value()).containsExactly("/api/v1/auth/email-verification/request");
            RateLimited requestLimits = request.getAnnotation(RateLimited.class);
            assertThat(requestLimits.total()).isEqualTo(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL);
            assertThat(requestLimits.ip()).isEmpty();

            Method confirm = EmailVerificationController.class.getMethod("confirm", EmailVerificationConfirmRequest.class);
            assertThat(confirm.getAnnotation(PostMapping.class).value()).containsExactly("/api/v1/auth/email-verification/confirm");
            RateLimited confirmLimits = confirm.getAnnotation(RateLimited.class);
            assertThat(confirmLimits.total()).isEqualTo(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL);
            assertThat(confirmLimits.ip()).containsExactly(RateLimitPolicy.TOKEN_CONFIRM_IP);

            RateLimited x4Confirm = PasswordResetController.class.getMethod("confirm", PasswordResetConfirmRequest.class)
                    .getAnnotation(RateLimited.class);
            assertThat(x4Confirm.ip()).containsExactly(confirmLimits.ip());   // 새 IP 버킷이 아니라 같은 정책 단위

            assertThat(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL.limit()).isEqualTo(60);
            assertThat(RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL.window()).isEqualTo(Duration.ofMinutes(1));
            assertThat(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL.limit()).isEqualTo(120);
            assertThat(RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL.window()).isEqualTo(Duration.ofMinutes(1));
            assertThat(RateLimitPolicy.TOKEN_CONFIRM_IP.limit()).isEqualTo(10);
            assertThat(RateLimitPolicy.TOKEN_CONFIRM_IP.window()).isEqualTo(Duration.ofMinutes(15));
        }

        @Test
        void securityPathConstantsMatchTheApi() {
            assertThat(SecurityConfig.EMAIL_VERIFICATION_REQUEST_PATH).isEqualTo("/api/v1/auth/email-verification/request");
            assertThat(SecurityConfig.EMAIL_VERIFICATION_CONFIRM_PATH).isEqualTo("/api/v1/auth/email-verification/confirm");
        }
    }

    // ================================================================== 회원가입

    @Nested
    class Signup {

        private final UserRepository users = mock(UserRepository.class);
        private final PasswordEncoder encoder = mock(PasswordEncoder.class);
        private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
        private final EmailVerificationWriter emailVerification = mock(EmailVerificationWriter.class);
        private final JwtTokenService tokens = mock(JwtTokenService.class);

        private AuthService service() {
            when(encoder.encode(anyString())).thenReturn("$2a$10$dummy");
            return new AuthService(users, encoder, tokens, lockTimeout, emailVerification);
        }

        @Test
        void signupInsertsThenIssuesTheFirstTokenForTheNewUserAndKeepsTheResponse() {
            AuthService s = service();
            User user = mock(User.class);
            when(user.getId()).thenReturn(USER);
            when(user.getEmail()).thenReturn(EMAIL);
            when(user.getCreatedAt()).thenReturn(NOW);
            when(users.insertIfEmailAvailable(eq(EMAIL), anyString(), isNull())).thenReturn(1);
            when(users.findByEmailIgnoringCase(EMAIL)).thenReturn(Optional.of(user));

            UserResponse r = s.signup(new SignupRequest(EMAIL, "Passw0rd!demo"));

            InOrder order = inOrder(users, emailVerification);
            order.verify(users).insertIfEmailAvailable(eq(EMAIL), anyString(), isNull());
            order.verify(users).findByEmailIgnoringCase(EMAIL);
            order.verify(emailVerification).issueAtSignup(USER, EMAIL);
            assertThat(r.userId()).isEqualTo(USER);
            assertThat(r.role()).isNull();
            assertThat(r.emailVerified()).isNull();
            verifyNoInteractions(lockTimeout);   // 회원가입에 lock_timeout을 새로 두지 않는다(결정 5)
        }

        @Test
        void aDuplicateEmailIs409WithTheConfirmedMessageAndIssuesNothing() {
            AuthService s = service();
            when(users.insertIfEmailAvailable(eq(EMAIL), anyString(), isNull())).thenReturn(0);

            ApiException e = catchThrowableOfType(ApiException.class, () -> s.signup(new SignupRequest(EMAIL, "Passw0rd!demo")));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.EMAIL_ALREADY_EXISTS);
            assertThat(e.errorCode().status()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getMessage()).isEqualTo("이미 등록된 이메일입니다. 다른 이메일을 입력해 주세요.");
            verifyNoInteractions(emailVerification);
        }

        @Test
        void aTokenIssueFailureIsNotTurnedInto409() {
            AuthService s = service();
            User user = mock(User.class);
            when(user.getId()).thenReturn(USER);
            when(user.getEmail()).thenReturn(EMAIL);
            when(users.insertIfEmailAvailable(eq(EMAIL), anyString(), isNull())).thenReturn(1);
            when(users.findByEmailIgnoringCase(EMAIL)).thenReturn(Optional.of(user));
            RuntimeException failure = new org.springframework.dao.DataAccessResourceFailureException("unit-test insert failure");
            doThrow(failure).when(emailVerification).issueAtSignup(USER, EMAIL);

            assertThatThrownBy(() -> s.signup(new SignupRequest(EMAIL, "Passw0rd!demo"))).isSameAs(failure);
        }

        /**
         * 2026-12-11 후속 승인으로 X5 이전 4인자 생성자(테스트 호환용, 회원가입 거부)를 없앴다. AuthService에는 필수 의존성
         * 5개를 모두 받는 public 생성자 하나만 있어, 인증 토큰 발급 의존성 없이 AuthService를 만들 경로가 없는지 확인한다.
         */
        @Test
        void authServiceHasOnlyOneConstructorWithAllRequiredDependencies() {
            java.lang.reflect.Constructor<?>[] constructors = AuthService.class.getDeclaredConstructors();
            assertThat(constructors).hasSize(1);
            assertThat(constructors[0].getParameterTypes()).containsExactly(UserRepository.class, PasswordEncoder.class,
                    JwtTokenService.class, AccountLockTimeout.class, EmailVerificationWriter.class);
            assertThat(java.lang.reflect.Modifier.isPublic(constructors[0].getModifiers())).isTrue();
        }

        @Test
        void signupStaysOneTransaction() throws NoSuchMethodException {
            assertThat(AuthService.class.getMethod("signup", SignupRequest.class).getAnnotation(Transactional.class)).isNotNull();
        }
    }
}
