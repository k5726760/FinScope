package com.soloproject.backend.account.password;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * 현재 비밀번호 확인 (API §10.6, SPEC §11.4). 대상은 인증 주체 본인뿐이다. JWT 필요, 이메일 인증 예외, 점검 중 차단({@link SecurityConfig}).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class PasswordVerificationController {

    private final PasswordVerificationService service;

    public PasswordVerificationController(PasswordVerificationService service) {
        this.service = service;
    }

    @Operation(summary = "현재 비밀번호 확인", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "본인의 현재 비밀번호가 맞는지만 확인한다. 데이터·토큰·세션을 바꾸지 않고, 확인 결과가 다른 요청의 검증을 대신하지 않는다"
                    + "(회원 탈퇴는 자기 요청에서 비밀번호를 다시 확인). 이메일 인증 전에도 쓸 수 있고 점검 중에는 503이다")
    @ApiResponse(responseCode = "204", description = "일치함")
    @ApiResponse(responseCode = "400", description = "CURRENT_PASSWORD_MISMATCH: 현재 비밀번호가 틀림 / INVALID_REQUEST: currentPassword 누락 "
            + "또는 지원하지 않는 입력 항목")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 토큰 무효 또는 탈퇴한 계정")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 같은 사용자의 확인 15분 10회(결과와 관계없음) 또는 현재 비밀번호 불일치 "
            + "15분 5회(비밀번호 변경·회원 탈퇴와 합산)를 넘음",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PostMapping(SecurityConfig.PASSWORD_VERIFICATION_PATH)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void verify(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PasswordVerificationRequest request) {
        service.verify(CurrentUser.id(jwt), CurrentUser.tokenVersion(jwt), request);
    }
}
