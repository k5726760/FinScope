package com.soloproject.backend.auth;

import java.net.URI;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.security.CurrentUser;

import com.soloproject.backend.global.openapi.OpenApiConfig;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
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

    public AuthController(AuthService authService, AccountLockTimeout accountLockTimeout) {
        this.authService = authService;
        this.accountLockTimeout = accountLockTimeout;
    }

    @Operation(summary = "회원가입 (인증 불필요)", description = "email 100자 이하, password 8자 이상·UTF-8 72바이트 이하. 이메일 중복은 대소문자 무시")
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
    @PostMapping("/api/v1/auth/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    @Operation(summary = "내 정보", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "role(ROLE_USER·ROLE_ADMIN)과 emailVerified를 함께 준다 (PX X1)")
    @ApiResponse(responseCode = "200", description = "인증된 사용자")
    @GetMapping("/api/v1/me")
    public UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        return authService.me(CurrentUser.id(jwt));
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
}
