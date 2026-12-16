package com.soloproject.backend.auth;

import java.net.URI;
import java.util.Locale;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.auth.dto.PasswordChangeRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.ratelimit.FixedWindowRateLimiter;
import com.soloproject.backend.global.ratelimit.RateLimitDecision;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimited;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;

import com.soloproject.backend.global.openapi.OpenApiConfig;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/** 인증 API (API §2.4). 사용자 ID는 항상 인증 주체(JWT sub)에서 얻는다 (AGENTS §5). */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class AuthController {

    private final AuthService authService;
    private final AccountLockTimeout accountLockTimeout;
    private final FixedWindowRateLimiter rateLimiter;
    private final PasswordChangeService passwordChangeService;

    public AuthController(AuthService authService, AccountLockTimeout accountLockTimeout,
                          FixedWindowRateLimiter rateLimiter, PasswordChangeService passwordChangeService) {
        this.authService = authService;
        this.accountLockTimeout = accountLockTimeout;
        this.rateLimiter = rateLimiter;
        this.passwordChangeService = passwordChangeService;
    }

    @Operation(summary = "회원가입 (인증 불필요)", description = "email 100자 이하, password 8~20자. 이메일 중복은 대소문자 무시. "
            + "nickname은 선택(2~12자, 한글·영문·숫자·_·-, 생략·null·빈 값이면 미등록, PY Y1)")
    @ApiResponse(responseCode = "201", description = "가입됨",
            headers = @Header(name = "Location", description = "/api/v1/me"))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 입력 검증 실패(errors에 필드별 사유)")
    @ApiResponse(responseCode = "409", description = "EMAIL_ALREADY_EXISTS")
    @PostMapping("/api/v1/auth/signup")
    public ResponseEntity<UserResponse> signup(@Valid @RequestBody SignupRequest request) {
        return ResponseEntity.created(URI.create("/api/v1/me")).body(authService.signup(request));
    }

    @Operation(summary = "로그인 (인증 불필요)",
            description = "응답의 accessToken을 Swagger UI 우측 상단 Authorize에 넣으면 보호된 API를 호출할 수 있다(60분 유효)")
    @ApiResponse(responseCode = "200", description = "토큰 발급")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 입력 형식 오류")
    @ApiResponse(responseCode = "401", description = "INVALID_CREDENTIALS: 이메일이 없거나 비밀번호가 틀림(구분하지 않음)")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 로그인 전체 1분 120회, IP 1분 10회, 같은 이메일 실패 15분 5회 중 "
            + "하나를 넘음 (PX X2)", headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PostMapping("/api/v1/auth/login")
    @RateLimited(total = RateLimitPolicy.LOGIN_TOTAL, ip = RateLimitPolicy.LOGIN_IP)
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        // PX X2 요청 제한 순서 (SPEC §10.3): 2·3 전체·IP 한도는 RateLimitInterceptor(본문을 읽기 전) → 4 형식 검증(@Valid) →
        // 5 같은 이메일 실패 한도 1 예약(사용자 조회·BCrypt 전, 없는 이메일도 같은 키) → 6 로그인(기존 X1 단일 SELECT·dummy hash) →
        // 7 성공이면 같은 창일 때만 예약을 되돌린다. 실패(INVALID_CREDENTIALS)·DB 오류(500)는 예약을 그대로 둔다.
        RateLimitDecision failureSlot = rateLimiter.tryAcquire(RateLimitPolicy.LOGIN_FAILURE_EMAIL,
                normalizedEmailKey(request.email()));
        if (!failureSlot.allowed()) {
            throw ApiException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, failureSlot.retryAfterSeconds());
        }
        TokenResponse token = authService.login(request);
        rateLimiter.release(failureSlot.reservation());
        return token;
    }

    /**
     * 로그인 실패 한도의 이메일 키 (SPEC §10.3 키 정규화): {@code trim} 후 {@code Locale.ROOT} 소문자. 요청 제한 키에만 쓰며 로그인 조회·
     * 입력 검증은 기존 그대로다.
     */
    static String normalizedEmailKey(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    @Operation(summary = "내 정보", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "role(ROLE_USER·ROLE_ADMIN)과 emailVerified(PX X1), nickname(미등록이면 null, PY Y1)을 함께 준다. "
                    + "ETag는 프로필 버전이며 내 정보 수정(PATCH /api/v1/me)의 If-Match에 그대로 보낸다")
    @ApiResponse(responseCode = "200", description = "인증된 사용자",
            headers = @Header(name = "ETag", description = "프로필 버전. 내 정보 수정 시 If-Match에 그대로 보낸다",
                    schema = @Schema(type = "string", example = "\"0\"")))
    @GetMapping("/api/v1/me")
    public ResponseEntity<MeResponse> me(@AuthenticationPrincipal Jwt jwt) {
        MeResponse me = authService.me(CurrentUser.id(jwt));
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(me.profileVersion())).body(me);
    }

    /**
     * 모든 기기 로그아웃 (API §9.2, PX X1). 트랜잭션 바깥에서 잠금 대기 초과(55P03)만 503 RESOURCE_BUSY로 바꾼다.
     * 이미 인증을 통과해 실행 중인 요청은 끝까지 처리된다(SPEC §10.1 한계).
     */
    @Operation(summary = "모든 기기 로그아웃", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "token_version을 1 올려 지금까지 발급된 모든 토큰(현재 토큰 포함)을 무효로 한다. 다시 로그인해야 한다")
    @ApiResponse(responseCode = "204", description = "로그아웃됨")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 같은 사용자의 다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. "
            + "아무것도 반영되지 않았다",
            headers = @Header(name = "Retry-After", description = "5"))
    @PostMapping("/api/v1/me/logout-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logoutAll(@AuthenticationPrincipal Jwt jwt) {
        long userId = CurrentUser.id(jwt);
        accountLockTimeout.runVoid("logoutAll", () -> authService.logoutAll(userId));
    }

    /**
     * 비밀번호 변경 (API §9.2, SPEC §10.4 R10, PX X3). 사용자는 JWT에서만 얻는다. 검사 순서(SPEC §10.3): 인증 → 전체 한도(인터셉터, 본문을 읽기
     * 전) → 형식({@code @Valid}) → 현재 비밀번호 불일치 예약·BCrypt·쓰기 트랜잭션({@link PasswordChangeService}). 새 토큰을 발급하지 않는다.
     */
    @Operation(summary = "비밀번호 변경", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "현재 비밀번호를 확인하고 새 비밀번호(회원가입과 같은 규칙, 현재와 달라야 함)로 바꾼다. token_version을 1 올려 지금까지 "
                    + "발급된 모든 토큰(현재 토큰 포함)을 무효로 하고, 사용하지 않은 비밀번호 재설정 링크를 폐기한다. 새 토큰은 주지 않으므로 다시 "
                    + "로그인해야 한다. 이메일 인증 전에도 쓸 수 있다")
    @ApiResponse(responseCode = "204", description = "변경됨")
    @ApiResponse(responseCode = "400", description = "CURRENT_PASSWORD_MISMATCH: 현재 비밀번호가 틀림 / INVALID_REQUEST: 입력 형식 오류 "
            + "또는 새 비밀번호가 현재 비밀번호와 같음(errors[].field = newPassword)")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "409", description = "CONCURRENT_MODIFICATION: 다른 요청이 먼저 비밀번호를 바꿈. 아무것도 반영되지 않았다")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 비밀번호 변경 전체 1분 60회 또는 같은 사용자의 현재 비밀번호 불일치 "
            + "15분 5회를 넘음", headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 같은 사용자의 다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. "
            + "아무것도 반영되지 않았다",
            headers = @Header(name = "Retry-After", description = "5"))
    @PutMapping("/api/v1/me/password")
    @RateLimited(total = RateLimitPolicy.PASSWORD_CHANGE_TOTAL)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PasswordChangeRequest request) {
        passwordChangeService.change(CurrentUser.id(jwt), request);
    }
}
