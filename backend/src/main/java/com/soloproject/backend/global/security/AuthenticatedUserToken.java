package com.soloproject.backend.global.security;

import java.util.Collection;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * 요청당 사용자 조회(SPEC §10.1 ④)를 통과한 인증 객체 (PX X6).
 * <p>
 * 기존 {@link JwtAuthenticationToken} 계약(주체는 Jwt, 이름은 sub, 권한은 현재 DB 역할 하나)을 그대로 두고, 같은 조회에서 읽은
 * <b>현재</b> 이메일 인증 여부만 함께 담는다. 이메일 인증 여부는 JWT 클레임이 아니라 요청마다 DB에서 읽은 값이므로, 인증 확인 직후
 * 같은 JWT로 보낸 다음 요청부터 바로 반영된다(X5 계약: 새 JWT 발급 없음). 권한 목록에는 아무것도 더하지 않는다.
 * <p>
 * 이 타입이 아닌 인증 객체(익명, 다른 방식으로 만든 토큰, 프레임워크가 다시 만든 토큰)는 이메일 인증이 필요한 경로에서 허용되지 않는다
 * ({@link EmailVerifiedAuthorizationManager}, fail-closed).
 */
public class AuthenticatedUserToken extends JwtAuthenticationToken {

    private static final long serialVersionUID = 1L;

    private final boolean emailVerified;

    public AuthenticatedUserToken(Jwt jwt, Collection<? extends GrantedAuthority> authorities, String name,
                                  boolean emailVerified) {
        super(jwt, authorities, name);
        this.emailVerified = emailVerified;
    }

    /** 이번 요청의 인증 조회에서 읽은 email_verified_at이 NULL이 아니면 true */
    public boolean emailVerified() {
        return emailVerified;
    }
}
