package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * PX X6 이메일 인증 인가 규칙 단위 테스트 (DB·Spring 컨텍스트 없음, SPEC §10.4).
 * 실제 필터 체인을 거친 확인은 통합 테스트(EmailVerificationGateIntegrationTest)에서 한다.
 */
class EmailVerifiedAuthorizationManagerUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-11T01:00:00Z");

    private final EmailVerifiedAuthorizationManager manager = new EmailVerifiedAuthorizationManager();
    private final RequestAuthorizationContext context =
            new RequestAuthorizationContext(new MockHttpServletRequest("GET", "/api/v1/me/transactions"));

    private static Jwt jwt() {
        return Jwt.withTokenValue("token-value").header("alg", "HS256").subject("7").claim("ver", 0L)
                .issuedAt(NOW).expiresAt(NOW.plusSeconds(3600)).build();
    }

    private static AuthenticatedUserToken user(boolean emailVerified) {
        return new AuthenticatedUserToken(jwt(), List.of(new SimpleGrantedAuthority("ROLE_USER")), "7", emailVerified);
    }

    private AuthorizationResult decide(Authentication authentication) {
        return manager.authorize(() -> authentication, context);
    }

    @Test
    void verifiedAuthenticatedUserIsGranted() {
        assertThat(decide(user(true)).isGranted()).isTrue();
    }

    @Test
    void unverifiedAuthenticatedUserIsDeniedWithTheEmailNotVerifiedResult() {
        AuthorizationResult result = decide(user(false));

        assertThat(result.isGranted()).isFalse();
        assertThat(result).isInstanceOf(EmailNotVerifiedDecision.class);
    }

    @Test
    void anonymousUserIsDeniedWithAGenericResult() {
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));

        AuthorizationResult result = decide(anonymous);

        assertThat(result.isGranted()).isFalse();
        assertThat(result).isNotInstanceOf(EmailNotVerifiedDecision.class);   // 익명은 기존대로 401(인증 진입점)
    }

    @Test
    void notAuthenticatedObjectsAreDeniedEvenIfTheyClaimVerification() {
        AuthenticatedUserToken notAuthenticated = user(true);
        notAuthenticated.setAuthenticated(false);

        assertThat(decide(notAuthenticated).isGranted()).isFalse();
        assertThat(decide(null).isGranted()).isFalse();
        assertThat(manager.authorize(null, context).isGranted()).isFalse();
    }

    @Test
    void unexpectedAuthenticationTypesAreNeverGranted() {
        JwtAuthenticationToken plainJwt = new JwtAuthenticationToken(jwt(), List.of(new SimpleGrantedAuthority("ROLE_USER")), "7");
        Authentication password = UsernamePasswordAuthenticationToken.authenticated("7", null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        for (Authentication other : new Authentication[] {plainJwt, password}) {
            AuthorizationResult result = decide(other);
            assertThat(result.isGranted()).as(other.getClass().getSimpleName()).isFalse();
            assertThat(result).isNotInstanceOf(EmailNotVerifiedDecision.class);   // 일반 거부 → 기존 403 FORBIDDEN
        }
    }

    @Test
    void decisionUsesOnlyTheCurrentAuthenticationWithoutAnyRepository() {
        assertThat(EmailVerifiedAuthorizationManager.class.getDeclaredConstructors())
                .allSatisfy(c -> assertThat(c.getParameterCount()).isZero());   // DB·리포지토리 의존성 없음
        AtomicInteger reads = new AtomicInteger();
        Supplier<Authentication> supplier = () -> {
            reads.incrementAndGet();
            return user(true);
        };

        assertThat(manager.authorize(supplier, context).isGranted()).isTrue();
        assertThat(reads).hasValue(1);
    }
}
