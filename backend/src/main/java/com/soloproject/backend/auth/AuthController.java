package com.soloproject.backend.auth;

import java.net.URI;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.auth.dto.LoginRequest;
import com.soloproject.backend.auth.dto.SignupRequest;
import com.soloproject.backend.auth.dto.TokenResponse;
import com.soloproject.backend.auth.dto.UserResponse;
import com.soloproject.backend.global.security.CurrentUser;

import jakarta.validation.Valid;

/** 인증 API (API §2.4). 사용자 ID는 항상 인증 주체(JWT sub)에서 얻는다 (AGENTS §5). */
@RestController
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/api/v1/auth/signup")
    public ResponseEntity<UserResponse> signup(@Valid @RequestBody SignupRequest request) {
        return ResponseEntity.created(URI.create("/api/v1/me")).body(authService.signup(request));
    }

    @PostMapping("/api/v1/auth/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    @GetMapping("/api/v1/me")
    public UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        return authService.me(CurrentUser.id(jwt));
    }
}
