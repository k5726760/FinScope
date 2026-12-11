package com.soloproject.backend.auth;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.soloproject.backend.auth.dto.EmailVerificationAcceptedResponse;
import com.soloproject.backend.auth.dto.EmailVerificationConfirmRequest;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimited;
import com.soloproject.backend.global.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * 이메일 인증 API (API §9.2, SPEC §10.4 R12, PX X5). 재요청은 인증된 본인만(사용자는 JWT에서만 얻는다), 확인은 인증 없이 토큰으로 한다
 * (SecurityConfig가 확인 POST 경로만 연다). 검사 순서(SPEC §10.3): 인증 → 전체(→ IP) 한도({@code @RateLimited}, 본문을 읽기 전) →
 * 형식({@code @Valid}) → 업무 처리({@link EmailVerificationService}). X5는 미인증 사용자를 막지 않는다(차단은 X6).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class EmailVerificationController {

    private final EmailVerificationService emailVerificationService;

    public EmailVerificationController(EmailVerificationService emailVerificationService) {
        this.emailVerificationService = emailVerificationService;
    }

    @Operation(summary = "이메일 인증 메일 재요청", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "로그인한 사용자 자신의 이메일로 24시간 동안 한 번 쓸 수 있는 인증 링크를 다시 보낸다. 이전 인증 링크는 폐기된다. "
                    + "회원가입 때 보낸 메일을 포함해 60초 간격, 최근 1시간 3회까지다. 202는 메일 발송 성공을 뜻하지 않는다. "
                    + "이미 인증된 사용자는 아무것도 보내지 않고 204다")
    @ApiResponse(responseCode = "202", description = "인증 메일 발송 요청 접수")
    @ApiResponse(responseCode = "204", description = "이미 인증된 사용자 (본문 없음)")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 재요청 전체 1분 60회, 또는 같은 사용자의 60초 간격·최근 1시간 3회 발급 "
            + "제한을 넘음", headers = @Header(name = "Retry-After", description = "다음 발급이 가능해질 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 같은 사용자의 다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. "
            + "아무것도 반영되지 않았다", headers = @Header(name = "Retry-After", description = "5"))
    @PostMapping(SecurityConfig.EMAIL_VERIFICATION_REQUEST_PATH)
    @RateLimited(total = RateLimitPolicy.EMAIL_VERIFICATION_REQUEST_TOTAL)
    public ResponseEntity<EmailVerificationAcceptedResponse> request(@AuthenticationPrincipal Jwt jwt) {
        if (emailVerificationService.request(CurrentUser.id(jwt))) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(EmailVerificationAcceptedResponse.ACCEPTED);
        }
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "이메일 인증 확인 (인증 불필요)",
            description = "메일 링크의 토큰으로 이메일 인증을 완료한다. 이미 인증된 경우 기존 인증 시각을 유지한다. 새 토큰을 발급하지 않고 기존 로그인 토큰은 "
                    + "그대로 쓸 수 있다")
    @ApiResponse(responseCode = "204", description = "인증 완료 (본문 없음)")
    @ApiResponse(responseCode = "400", description = "INVALID_TOKEN: 토큰이 없거나 만료·사용·폐기됨(원인 구분 없음) / INVALID_REQUEST: 입력 형식 오류")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 인증 확인 전체 1분 120회 또는 토큰 확인 IP 15분 10회(비밀번호 재설정 확인과 "
            + "같은 카운터)를 넘음", headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 같은 사용자의 다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. "
            + "아무것도 반영되지 않았다", headers = @Header(name = "Retry-After", description = "5"))
    @PostMapping(SecurityConfig.EMAIL_VERIFICATION_CONFIRM_PATH)
    @RateLimited(total = RateLimitPolicy.EMAIL_VERIFICATION_CONFIRM_TOTAL, ip = RateLimitPolicy.TOKEN_CONFIRM_IP)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@Valid @RequestBody EmailVerificationConfirmRequest request) {
        emailVerificationService.confirm(request);
    }
}
