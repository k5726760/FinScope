package com.soloproject.backend.auth;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.auth.dto.PasswordResetAcceptedResponse;
import com.soloproject.backend.auth.dto.PasswordResetConfirmRequest;
import com.soloproject.backend.auth.dto.PasswordResetRequest;
import com.soloproject.backend.auth.dto.PasswordResetVerificationRequest;
import com.soloproject.backend.global.config.SecurityConfig;
import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimited;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * 비밀번호 재설정 API (API §9.2, SPEC §10.4 R11·R13·S7, PX X4). 인증 없이 호출한다(SecurityConfig가 세 POST 경로만 연다).
 * 검사 순서(SPEC §10.3): 전체 → IP({@code @RateLimited}, 본문을 읽기 전) → 형식({@code @Valid}) → 업무 처리({@link PasswordResetService}).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class PasswordResetController {

    private final PasswordResetService passwordResetService;

    public PasswordResetController(PasswordResetService passwordResetService) {
        this.passwordResetService = passwordResetService;
    }

    @Operation(summary = "비밀번호 재설정 요청 (인증 불필요)",
            description = "가입 여부와 관계없이 같은 202와 같은 본문을 준다. 가입된 이메일이면 15분 동안 한 번 쓸 수 있는 재설정 링크를 메일로 보낸다"
                    + "(같은 계정 최근 1시간 3회까지, 넘어도 202). 202는 메일 발송 성공을 뜻하지 않는다")
    @ApiResponse(responseCode = "202", description = "접수됨 (계정 존재·한도 초과와 관계없이 같은 응답)")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 이메일 형식 오류")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 재설정 요청 전체 1시간 120회 또는 IP 1시간 5회를 넘음",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PostMapping(SecurityConfig.PASSWORD_RESET_REQUEST_PATH)
    @RateLimited(total = RateLimitPolicy.PASSWORD_RESET_REQUEST_TOTAL, ip = RateLimitPolicy.PASSWORD_RESET_REQUEST_IP)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PasswordResetAcceptedResponse request(@Valid @RequestBody PasswordResetRequest request) {
        passwordResetService.request(request);
        return PasswordResetAcceptedResponse.ACCEPTED;
    }

    @Operation(summary = "비밀번호 재설정 링크 확인 (인증 불필요)",
            description = "메일 링크의 토큰을 지금 쓸 수 있는지만 확인한다. 토큰을 소비하지 않고 아무 값도 바꾸지 않으며 회원 정보를 주지 않는다. "
                    + "204를 받은 뒤에도 만료되거나 사용될 수 있으므로 재설정 확인이 토큰을 다시 검사한다")
    @ApiResponse(responseCode = "204", description = "지금 쓸 수 있는 링크")
    @ApiResponse(responseCode = "400", description = "INVALID_TOKEN: 토큰이 없거나 만료·사용·폐기됨(원인 구분 없음) / INVALID_REQUEST: 입력 형식 오류")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 링크 확인 전체 1분 120회 또는 IP 15분 30회를 넘음",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PostMapping(SecurityConfig.PASSWORD_RESET_VERIFICATION_PATH)
    @RateLimited(total = RateLimitPolicy.PASSWORD_RESET_VERIFICATION_TOTAL, ip = RateLimitPolicy.PASSWORD_RESET_VERIFICATION_IP)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void verify(@Valid @RequestBody PasswordResetVerificationRequest request) {
        passwordResetService.verify(request);
    }

    @Operation(summary = "비밀번호 재설정 확인 (인증 불필요)",
            description = "메일 링크의 토큰과 새 비밀번호(회원가입과 같은 규칙)로 비밀번호를 바꾼다. token_version을 1 올려 기존 토큰을 모두 무효로 하고, "
                    + "이메일 미인증이면 인증 완료로 처리한다. 새 토큰은 주지 않으므로 다시 로그인해야 한다")
    @ApiResponse(responseCode = "204", description = "재설정됨")
    @ApiResponse(responseCode = "400", description = "INVALID_TOKEN: 토큰이 없거나 만료·사용·폐기됨(원인 구분 없음) / INVALID_REQUEST: 입력 형식 오류")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 재설정 확인 전체 1분 120회 또는 토큰 확인 IP 15분 10회를 넘음",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "RESOURCE_BUSY: 같은 사용자의 다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. "
            + "아무것도 반영되지 않았다", headers = @Header(name = "Retry-After", description = "5"))
    @PostMapping(SecurityConfig.PASSWORD_RESET_CONFIRM_PATH)
    @RateLimited(total = RateLimitPolicy.PASSWORD_RESET_CONFIRM_TOTAL, ip = RateLimitPolicy.TOKEN_CONFIRM_IP)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@Valid @RequestBody PasswordResetConfirmRequest request) {
        passwordResetService.confirm(request);
    }
}
