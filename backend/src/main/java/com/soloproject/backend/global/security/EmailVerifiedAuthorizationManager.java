package com.soloproject.backend.global.security;

import java.util.function.Supplier;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/**
 * 이메일 인증을 마친 사용자만 통과시키는 인가 규칙 (PX X6, SPEC §10.4 R12 B안).
 * <ul>
 *   <li>{@link AuthenticatedUserConverter}가 만든 {@link AuthenticatedUserToken}(서명·만료·ver·사용자 조회를 모두 통과)이고
 *       이메일 인증을 마쳤으면 허용한다.</li>
 *   <li>같은 토큰인데 미인증이면 {@link EmailNotVerifiedDecision} → {@code 403 EMAIL_NOT_VERIFIED}.</li>
 *   <li>그 밖의 인증 객체(익명, 인증되지 않은 객체, 예상하지 못한 타입)는 일반 거부다. 익명은 기존대로 401(인증 진입점),
 *       나머지는 기존 {@code 403 FORBIDDEN}이다. 어떤 경우에도 무조건 허용하지 않는다.</li>
 *   <li>DB를 다시 읽지 않는다. 판단에 쓰는 값은 이번 요청의 인증 조회 결과뿐이다(요청당 사용자 조회 1회 유지).</li>
 * </ul>
 * 이 검사는 보안 필터 체인의 인가 단계에서 실행되므로 거부되면 컨트롤러·서비스·트랜잭션·multipart 처리가 시작되지 않는다.
 * 운영 우회 스위치는 없다.
 */
@Component
public class EmailVerifiedAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    private static final AuthorizationDecision GRANTED = new AuthorizationDecision(true);
    private static final AuthorizationDecision DENIED = new AuthorizationDecision(false);

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
                                         RequestAuthorizationContext context) {
        Authentication current = authentication == null ? null : authentication.get();
        if (current instanceof AuthenticatedUserToken user && user.isAuthenticated()) {
            return user.emailVerified() ? GRANTED : EmailNotVerifiedDecision.INSTANCE;
        }
        return DENIED;
    }
}
