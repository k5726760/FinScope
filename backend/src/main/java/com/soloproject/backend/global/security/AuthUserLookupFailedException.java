package com.soloproject.backend.global.security;

import org.springframework.security.authentication.AuthenticationServiceException;

/**
 * 요청당 인증 조회(users) 중 DB 오류 (SPEC §10.1, PX X1). 인증을 통과시키지 않고(fail-closed)
 * {@link JsonSecurityErrorHandler}가 공통 형식 500 INTERNAL_ERROR로 응답한다. 401·403으로 바꾸지 않는다.
 * <p>
 * 메시지에는 원인 예외의 내용(SQL·사용자 정보)을 넣지 않는다. 원인은 서버 로그에서 타입만 남긴다.
 */
public class AuthUserLookupFailedException extends AuthenticationServiceException {

    private static final long serialVersionUID = 1L;

    public AuthUserLookupFailedException(Throwable cause) {
        super("authentication user lookup failed", cause);
    }
}
