package com.soloproject.backend.global.security;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorityAuthorizationDecision;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;

import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * Security 필터 단계의 오류도 공통 형식으로 응답한다 (AGENTS §7, SPEC §10.1).
 * - 인증 없음·토큰 만료·위조·ver 없음·ver 불일치·사용자 없음: 401 UNAUTHORIZED
 * - 역할 부족(관리자 API를 ROLE_ADMIN이 아닌 사용자가 호출): 403 FORBIDDEN (PX X1, 이전에는 404였다)
 * - 이메일 미인증 사용자가 이메일 인증이 필요한 API를 호출: 403 EMAIL_NOT_VERIFIED (PX X6). 인가 결과가
 *   {@link EmailNotVerifiedDecision}인 거부만 이 코드이고, 그 밖의 모든 접근 거부는 기존 403 FORBIDDEN이다.
 * - 요청당 인증 조회 중 DB 오류: 500 INTERNAL_ERROR (fail-closed, 401·403으로 바꾸지 않는다)
 * 소유권 위반·없는 리소스의 404는 서비스의 user_id 조건 조회가 정하며 이 처리기와 무관하다(AGENTS §5).
 * <p>
 * Bearer 토큰 인증 실패는 {@code BearerTokenAuthenticationFilter}에 직접 지정한 {@link #onAuthenticationFailure}로 온다
 * (SecurityConfig). 프레임워크 기본 실패 처리 방식이 바뀌어도 인증 조회 오류가 401이나 /error 응답으로 새지 않게 하기 위해서다.
 */
@Component
public class JsonSecurityErrorHandler implements AuthenticationEntryPoint, AccessDeniedHandler, AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(JsonSecurityErrorHandler.class);

    /** {@code SecurityConfig}의 {@code hasRole("ADMIN")}이 요구하는 권한 이름 */
    static final String ADMIN_AUTHORITY = "ROLE_ADMIN";

    private final ErrorResponseFactory factory;
    private final JsonMapper jsonMapper;

    public JsonSecurityErrorHandler(ErrorResponseFactory factory, JsonMapper jsonMapper) {
        this.factory = factory;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
            throws IOException {
        if (e instanceof AuthUserLookupFailedException lookup) {
            lookupFailed(request, response, lookup);
            return;
        }
        write(response, factory.create(ErrorCode.UNAUTHORIZED, request), ErrorCode.UNAUTHORIZED);
    }

    /** Bearer 토큰 인증 실패: 인증 조회 DB 오류만 500, 나머지는 기존 401 */
    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException e) throws IOException {
        commence(request, response, e);
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
            throws IOException {
        ErrorCode code = emailNotVerified(e) ? ErrorCode.EMAIL_NOT_VERIFIED : ErrorCode.FORBIDDEN;
        if (code == ErrorCode.FORBIDDEN && adminRoleRequired(e)) {
            // 2026-12-15 X13 오류 문구 개선 1-3: 관리자 API 역할 규칙 거부만 관리자 문구. 코드·상태·형식은 그대로
            write(response, factory.create(code, ErrorCode.ADMIN_REQUIRED_MESSAGE, request, null), code);
            return;
        }
        write(response, factory.create(code, request), code);
    }

    /**
     * 관리자 API 역할 규칙({@code hasRole("ADMIN")})의 거부만 구분한다. 결과 타입과 요구 권한으로만 판단하고 요청 경로·예외 메시지는 보지 않는다.
     * 그 밖의 거부(일반 FORBIDDEN·이메일 인증)는 기존 문구를 쓴다.
     */
    static boolean adminRoleRequired(AccessDeniedException e) {
        return e instanceof AuthorizationDeniedException denied
                && denied.getAuthorizationResult() instanceof AuthorityAuthorizationDecision decision
                && !decision.isGranted()
                && decision.getAuthorities().stream().anyMatch(a -> ADMIN_AUTHORITY.equals(a.getAuthority()));
    }

    /** 이메일 인증 전용 거부만 구분한다. 결과 타입으로만 판단하고 요청 경로·예외 메시지는 보지 않는다 */
    static boolean emailNotVerified(AccessDeniedException e) {
        return e instanceof AuthorizationDeniedException denied
                && denied.getAuthorizationResult() instanceof EmailNotVerifiedDecision;
    }

    /** 응답에는 공통 형식과 traceId만 준다. 로그에는 원인 예외의 타입만 남긴다(메시지에 SQL·값이 있을 수 있음, AGENTS §5) */
    private void lookupFailed(HttpServletRequest request, HttpServletResponse response, AuthUserLookupFailedException e)
            throws IOException {
        ErrorResponse body = factory.create(ErrorCode.INTERNAL_ERROR, request);
        Throwable cause = e.getCause();
        log.error("Authentication user lookup failed traceId={} type={}", body.traceId(),
                cause == null ? e.getClass().getName() : cause.getClass().getName());
        write(response, body, ErrorCode.INTERNAL_ERROR);
    }

    /**
     * 필터에서 직접 쓰는 오류 응답 (PX X9 점검 503). 공통 형식·traceId이고 {@code retryAfterSeconds}가 있으면 {@code Retry-After}를 준다.
     */
    public void writeError(HttpServletRequest request, HttpServletResponse response, ErrorCode code, Long retryAfterSeconds)
            throws IOException {
        if (retryAfterSeconds != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        write(response, factory.create(code, request), code);
    }

    /**
     * 필터에서 직접 쓰는 오류 응답에 기본 문구 대신 지정 문구를 쓴다 (PY Y2 프로필 사진 사전 검사의 {@code 413 FILE_TOO_LARGE} 사진 문구).
     * 상태·코드·형식은 {@link #writeError(HttpServletRequest, HttpServletResponse, ErrorCode, Long)}와 같다.
     */
    public void writeError(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String message,
                           Long retryAfterSeconds) throws IOException {
        if (retryAfterSeconds != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        }
        write(response, factory.create(code, message, request, null), code);
    }

    private void write(HttpServletResponse response, ErrorResponse body, ErrorCode code) throws IOException {
        response.setStatus(code.status().value());
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        jsonMapper.writeValue(response.getOutputStream(), body);
    }
}
