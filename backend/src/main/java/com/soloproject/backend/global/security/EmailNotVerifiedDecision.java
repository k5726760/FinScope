package com.soloproject.backend.global.security;

import org.springframework.security.authorization.AuthorizationDecision;

/**
 * 이메일 미인증 때문에 거부했다는 인가 결과 (PX X6, SPEC §6·§10.4).
 * <p>
 * {@code AuthorizationFilter}는 거부 결과를 {@code AuthorizationDeniedException}에 담아 던지고, {@link JsonSecurityErrorHandler}는
 * 그 결과가 이 타입일 때만 {@code 403 EMAIL_NOT_VERIFIED}로 응답한다. 다른 모든 거부는 기존 {@code 403 FORBIDDEN}이다.
 */
public final class EmailNotVerifiedDecision extends AuthorizationDecision {

    private static final long serialVersionUID = 1L;

    static final EmailNotVerifiedDecision INSTANCE = new EmailNotVerifiedDecision();

    private EmailNotVerifiedDecision() {
        super(false);
    }

    private Object readResolve() {
        return INSTANCE;
    }
}
