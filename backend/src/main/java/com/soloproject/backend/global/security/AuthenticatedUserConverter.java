package com.soloproject.backend.global.security;

import java.util.List;
import java.util.Optional;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import com.soloproject.backend.user.AuthUserState;
import com.soloproject.backend.user.UserRepository;

/**
 * 서명·만료·sub·ver 형식 검증을 통과한 JWT를 현재 DB 상태로 확인한다 (SPEC §10.1 ④·⑤, PX X1).
 * <ul>
 *   <li>users PK를 <b>요청당 1회</b> 잠금·캐시 없이 읽는다.</li>
 *   <li>행이 없거나 {@code token_version ≠ ver}이면 401(사유는 드러내지 않는다).</li>
 *   <li>권한은 JWT가 아니라 조회한 현재 DB 역할 하나로 만든다. JWT에는 역할 클레임이 없다.</li>
 *   <li>조회 중 DB 오류는 {@link AuthUserLookupFailedException} → 500. 인증을 통과시키지 않는다.</li>
 *   <li>주체는 Jwt 그대로 둔다. 컨트롤러의 {@code @AuthenticationPrincipal Jwt}·{@code CurrentUser.id(jwt)} 계약이 바뀌지 않는다.</li>
 *   <li>이메일 인증 상태는 X1에서 읽기만 하고 막지 않았다. X6부터는 같은 조회 결과를 {@link AuthenticatedUserToken}에 담아
 *       {@link EmailVerifiedAuthorizationManager}가 쓴다. 추가 조회·캐시·잠금은 없고 권한 목록도 그대로다(이메일 인증용 권한을 더하지 않는다).</li>
 * </ul>
 */
@Component
public class AuthenticatedUserConverter implements Converter<Jwt, JwtAuthenticationToken> {

    private final UserRepository users;

    public AuthenticatedUserConverter(UserRepository users) {
        this.users = users;
    }

    @Override
    public AuthenticatedUserToken convert(Jwt jwt) {
        long userId = subject(jwt);
        long version = JwtConfig.tokenVersion(jwt);
        if (version < 0) {
            throw invalid();   // 디코더 검증을 거쳤으면 오지 않는다. 방어적으로 한 번 더 확인
        }
        Optional<AuthUserState> state;
        try {
            state = loadState(userId);
        } catch (RuntimeException e) {
            throw new AuthUserLookupFailedException(e);
        }
        AuthUserState user = state.orElseThrow(AuthenticatedUserConverter::invalid);
        if (user.tokenVersion() != version) {
            throw invalid();
        }
        return new AuthenticatedUserToken(jwt, List.of(new SimpleGrantedAuthority(user.role())), jwt.getSubject(),
                user.emailVerified());
    }

    /** 요청당 인증 조회 1회 (테스트에서 호출 횟수·DB 오류를 확인하는 지점) */
    Optional<AuthUserState> loadState(long userId) {
        return users.findAuthState(userId);
    }

    private static long subject(Jwt jwt) {
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException | NullPointerException e) {
            throw invalid();
        }
    }

    private static InvalidBearerTokenException invalid() {
        return new InvalidBearerTokenException("invalid token");
    }
}
