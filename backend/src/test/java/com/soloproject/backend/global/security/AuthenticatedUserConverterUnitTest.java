package com.soloproject.backend.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.soloproject.backend.user.AuthUserState;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PX X1, SPEC §10.1 ④·⑤): 인증 변환기가 요청당 사용자 조회 1회로 존재·token_version·현재 DB 역할을 확인하는지.
 * 저장소는 Mockito 목이다(DB·Spring 컨텍스트 없음).
 */
class AuthenticatedUserConverterUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-10T01:00:00Z");

    private final UserRepository users = mock(UserRepository.class);
    private final AuthenticatedUserConverter converter = new AuthenticatedUserConverter(users);

    private static Jwt jwt(String sub, Object ver) {
        Jwt.Builder b = Jwt.withTokenValue("token-value").header("alg", "HS256").subject(sub)
                .issuedAt(NOW).expiresAt(NOW.plusSeconds(3600));
        if (ver != null) {
            b.claim("ver", ver);
        }
        return b.build();
    }

    @Test
    void matchingVersionAuthenticatesWithTheCurrentDbRoleAndKeepsJwtAsPrincipal() {
        Jwt jwt = jwt("7", 3L);
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_ADMIN", 3L, null)));

        JwtAuthenticationToken auth = converter.convert(jwt);

        assertThat(auth.getPrincipal()).isSameAs(jwt);
        assertThat(auth.getToken()).isSameAs(jwt);
        assertThat(auth.getName()).isEqualTo("7");
        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");
        assertThat(CurrentUser.id((Jwt) auth.getPrincipal())).isEqualTo(7L);   // 컨트롤러 계약 그대로
        verify(users, times(1)).findAuthState(7L);
        verifyNoMoreInteractions(users);
    }

    @Test
    void ordinaryUserGetsOnlyRoleUser() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_USER", 0L, NOW)));

        assertThat(converter.convert(jwt("7", 0L)).getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_USER");
    }

    @Test
    void unverifiedEmailIsNotBlockedInX1() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_USER", 0L, null)));

        assertThat(converter.convert(jwt("7", 0L)).isAuthenticated()).isTrue();   // 차단은 X6
    }

    @Test
    void missingUserIsUnauthorized() {
        when(users.findAuthState(7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> converter.convert(jwt("7", 0L))).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test
    void versionMismatchInEitherDirectionIsUnauthorized() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_ADMIN", 2L, null)));

        assertThatThrownBy(() -> converter.convert(jwt("7", 1L))).isInstanceOf(InvalidBearerTokenException.class);
        assertThatThrownBy(() -> converter.convert(jwt("7", 3L))).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test
    void missingOrInvalidVersionIsUnauthorizedWithoutLookup() {
        for (Object ver : new Object[] {null, -1L, "0", 0.0d}) {
            assertThatThrownBy(() -> converter.convert(jwt("7", ver))).as(String.valueOf(ver))
                    .isInstanceOf(InvalidBearerTokenException.class);
        }
        verify(users, never()).findAuthState(anyLong());
    }

    @Test
    void lookupFailureIsFailClosedAsServiceErrorWithoutLeakingTheCause() {
        when(users.findAuthState(7L)).thenThrow(
                new DataAccessResourceFailureException("SELECT ... WHERE id = 7 password_hash=secret"));

        assertThatThrownBy(() -> converter.convert(jwt("7", 0L)))
                .isInstanceOf(AuthUserLookupFailedException.class)
                .isInstanceOf(AuthenticationServiceException.class)
                .isNotInstanceOf(InvalidBearerTokenException.class)
                .hasMessageNotContaining("SELECT").hasMessageNotContaining("secret")
                .hasCauseInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void anyRuntimeFailureDuringLookupIsTreatedTheSameWay() {
        when(users.findAuthState(7L)).thenThrow(new IllegalStateException("pool closed"));

        assertThatThrownBy(() -> converter.convert(jwt("7", 0L))).isInstanceOf(AuthUserLookupFailedException.class);
    }

    // ------------------------------------------------------------------ PX X6: 이메일 인증 상태 전달 (추가 조회·권한 없음)

    @Test
    void x6UnverifiedUserIsCarriedAsNotVerifiedWithTheSameSingleRoleAndOneLookup() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_USER", 0L, null)));

        AuthenticatedUserToken auth = converter.convert(jwt("7", 0L));

        assertThat(auth.isAuthenticated()).isTrue();
        assertThat(auth.emailVerified()).isFalse();
        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_USER");
        assertThat(auth.getName()).isEqualTo("7");
        verify(users, times(1)).findAuthState(7L);
        verifyNoMoreInteractions(users);
    }

    @Test
    void x6VerifiedUserIsCarriedAsVerifiedWithoutAnyExtraAuthority() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_ADMIN", 2L, NOW)));

        AuthenticatedUserToken auth = converter.convert(jwt("7", 2L));

        assertThat(auth.emailVerified()).isTrue();
        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");
        verify(users, times(1)).findAuthState(7L);
        verifyNoMoreInteractions(users);
    }

    @Test
    void x6VerifiedStateDoesNotRescueAVersionMismatchOrAMissingUserOrALookupFailure() {
        when(users.findAuthState(7L)).thenReturn(Optional.of(new AuthUserState(7L, "ROLE_USER", 1L, NOW)));
        assertThatThrownBy(() -> converter.convert(jwt("7", 0L))).isInstanceOf(InvalidBearerTokenException.class);

        when(users.findAuthState(8L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> converter.convert(jwt("8", 0L))).isInstanceOf(InvalidBearerTokenException.class);

        when(users.findAuthState(9L)).thenThrow(new DataAccessResourceFailureException("down"));
        assertThatThrownBy(() -> converter.convert(jwt("9", 0L))).isInstanceOf(AuthUserLookupFailedException.class);
    }
}
