package com.soloproject.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.security.JwtConfig;
import com.soloproject.backend.global.security.JwtProperties;
import com.soloproject.backend.global.security.JwtTokenService;
import com.soloproject.backend.user.User;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PX X1, SPEC §10.1 로그인 경쟁 방지·§10.4 모든 기기 로그아웃): DB·Spring 컨텍스트 없이 Mockito 목으로
 * <ul>
 *   <li>로그인이 이메일 조회 SELECT 한 번에서 읽은 token_version으로 발급하고, BCrypt 비교 뒤 버전을 다시 읽지 않는지</li>
 *   <li>로그인에 트랜잭션이 없는지(BCrypt를 트랜잭션 밖에서 계산)</li>
 *   <li>모든 기기 로그아웃이 잠금 대기 제한 → users 잠금 → token_version + 1 순서이고 분석 버전을 건드리지 않는지</li>
 * </ul>
 * 실제 DB 경쟁은 LoginTokenVersionRaceIntegrationTest에서 확인한다.
 */
class AuthServiceTokenVersionUnitTest {

    private static final String SECRET = "unit-test-only-secret-0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-12-10T01:00:00Z");
    private static final String PASSWORD = "Passw0rd!demo";

    private final JwtProperties properties = new JwtProperties(SECRET, Duration.ofMinutes(60));
    private final JwtConfig config = new JwtConfig();
    private final JwtTokenService tokens = new JwtTokenService(config.jwtSigningKey(properties), properties,
            Clock.fixed(NOW, ZoneId.of("Asia/Seoul")));
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
    /** PX X5: AuthService의 필수 의존성(회원가입 최초 인증 토큰 발급). 이 클래스의 로그인·모든 기기 로그아웃은 쓰지 않는다 */
    private final EmailVerificationWriter emailVerification = mock(EmailVerificationWriter.class);

    private AuthService service() {
        when(encoder.encode(anyString())).thenReturn("$2a$10$dummy");
        return new AuthService(users, encoder, tokens, lockTimeout, emailVerification);
    }

    private static User user(long id, String hash, long tokenVersion) {
        User user = mock(User.class);
        when(user.getId()).thenReturn(id);
        when(user.getPasswordHash()).thenReturn(hash);
        when(user.getTokenVersion()).thenReturn(tokenVersion);
        return user;
    }

    private Object verOf(TokenResponse response) {
        return config.jwtDecoder(config.jwtSigningKey(properties), Clock.fixed(NOW, ZoneId.of("Asia/Seoul")))
                .decode(response.accessToken()).getClaims().get("ver");
    }

    @Test
    void loginIssuesTheVersionReadInTheSameSelectAndNeverRereadsIt() {
        AuthService service = service();
        AtomicLong dbVersion = new AtomicLong(4);
        User loaded = user(7L, "$2a$10$hash", dbVersion.get());
        when(users.findByEmailIgnoringCase("demo@example.com")).thenReturn(Optional.of(loaded));
        // BCrypt 비교 도중 다른 요청이 버전을 올린 상황: DB 값은 5가 되지만 로그인은 다시 읽지 않는다
        when(encoder.matches(PASSWORD, "$2a$10$hash")).thenAnswer(inv -> {
            dbVersion.incrementAndGet();
            return true;
        });

        TokenResponse response = service.login(new LoginRequest("demo@example.com", PASSWORD));

        assertThat(verOf(response)).isEqualTo(4L);
        assertThat(dbVersion.get()).isEqualTo(5L);   // 발급된 ver(4) ≠ 현재(5) → 다음 요청 인증에서 401
        verify(users, times(1)).findByEmailIgnoringCase("demo@example.com");
        verifyNoMoreInteractions(users);
    }

    @Test
    void wrongPasswordAndUnknownEmailStillLookTheSame() {
        AuthService service = service();
        User loaded = user(7L, "$2a$10$hash", 0L);
        when(users.findByEmailIgnoringCase("demo@example.com")).thenReturn(Optional.of(loaded));
        when(users.findByEmailIgnoringCase("nobody@example.com")).thenReturn(Optional.empty());

        for (String email : new String[] {"demo@example.com", "nobody@example.com"}) {
            assertThatThrownBy(() -> service.login(new LoginRequest(email, "Wrong-password-1")))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_CREDENTIALS));
        }
        verify(encoder).matches("Wrong-password-1", "$2a$10$dummy");   // 없는 이메일도 BCrypt 비교 1회 (기존 계약)
    }

    @Test
    void loginRunsWithoutATransactionSoBcryptIsOutsideIt() throws Exception {
        assertThat(AuthService.class.getMethod("login", LoginRequest.class).getAnnotation(Transactional.class)).isNull();
        assertThat(AuthService.class.getAnnotation(Transactional.class)).isNull();
    }

    @Test
    void logoutAllSetsLockTimeoutFirstThenLocksThenIncrementsOnlyTheTokenVersion() throws Exception {
        AuthService service = service();
        when(users.lockForAccountUpdate(7L)).thenReturn(Optional.of(7L));
        when(users.incrementTokenVersion(7L)).thenReturn(1);

        service.logoutAll(7L);

        InOrder order = inOrder(lockTimeout, users);
        order.verify(lockTimeout).apply();
        order.verify(users).lockForAccountUpdate(7L);
        order.verify(users).incrementTokenVersion(7L);
        verify(users, never()).incrementLedgerVersion(7L);
        verify(users, never()).incrementAnalysisVersion(7L);
        verifyNoMoreInteractions(users);
        assertThat(AuthService.class.getMethod("logoutAll", long.class).getAnnotation(Transactional.class)).isNotNull();
    }

    @Test
    void logoutAllForAMissingUserIsUnauthorizedAndChangesNothing() {
        AuthService service = service();
        when(users.lockForAccountUpdate(7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.logoutAll(7L)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED));
        verify(users, never()).incrementTokenVersion(7L);
    }

    @Test
    void lockTimeoutSetupFailureStopsBeforeAnyLock() {
        AuthService service = service();
        doThrow(new IllegalStateException("outside transaction")).when(lockTimeout).apply();

        assertThatThrownBy(() -> service.logoutAll(7L)).isInstanceOf(IllegalStateException.class);
        verifyNoMoreInteractions(users);
    }

    @Test
    void meReturnsRoleAndEmailVerifiedWhileSignupShapeStaysTheSame() {
        User user = mock(User.class);
        when(user.getId()).thenReturn(7L);
        when(user.getEmail()).thenReturn("demo@example.com");
        when(user.getCreatedAt()).thenReturn(NOW);
        when(user.getRole()).thenReturn("ROLE_ADMIN");
        when(user.getEmailVerifiedAt()).thenReturn(null);

        MeResponse me = MeResponse.from(user);   // PY Y1: 내 정보는 MeResponse로 옮김 (의도된 변경, 단언 동일)
        UserResponse signup = UserResponse.from(user);

        assertThat(me.role()).isEqualTo("ROLE_ADMIN");
        assertThat(me.emailVerified()).isFalse();
        assertThat(signup.role()).isNull();
        assertThat(signup.emailVerified()).isNull();
        when(user.getEmailVerifiedAt()).thenReturn(NOW);
        assertThat(MeResponse.from(user).emailVerified()).isTrue();
    }
}
