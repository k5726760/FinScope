package com.soloproject.backend.account.withdrawal;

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
import com.soloproject.backend.global.web.RequestIdFilter;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * 회원 탈퇴 (PY Y3, API §10.4, SPEC §11.4). 대상은 인증 주체 본인뿐이다(본문·경로·쿼리의 사용자 id를 받지 않는다). JWT 필요, 이메일 인증 예외,
 * 점검 중 차단({@link SecurityConfig}). {@code Idempotency-Key}를 받지 않는다. 엔드포인트 전체 버킷은 두지 않는다(고정 6개 유지).
 */
@Tag(name = "인증", description = "회원가입·로그인은 인증 불필요, 내 정보는 JWT 필요 (API §2)")
@RestController
public class WithdrawalController {

    private final WithdrawalService withdrawalService;

    public WithdrawalController(WithdrawalService withdrawalService) {
        this.withdrawalService = withdrawalService;
    }

    @Operation(summary = "회원 탈퇴", security = @SecurityRequirement(name = OpenApiConfig.BEARER),
            description = "현재 비밀번호를 확인한 뒤 계정과 모든 사용자 데이터(재무 프로필·거래·업로드·분석 결과·알림·계정 토큰·프로필 사진·업로드 원본)를 "
                    + "즉시 영구 삭제한다. 유예 기간·복구 기능이 없다. 기존 토큰은 모두 무효가 되고(재전송 포함 401), 같은 이메일로 바로 다시 가입할 수 있다"
                    + "(이전 데이터와 연결되지 않음). 이메일 인증 전에도 쓸 수 있고 점검 중에는 503이다. 마지막 관리자는 탈퇴할 수 없다. "
                    + "이미 만들어진 백업에서까지 즉시 지워지는 것은 아니다. 탈퇴 안내 메일은 보내지 않는다")
    @ApiResponse(responseCode = "204", description = "탈퇴됨")
    @ApiResponse(responseCode = "400", description = "CURRENT_PASSWORD_MISMATCH: 현재 비밀번호가 틀림 / INVALID_REQUEST: currentPassword 누락 "
            + "또는 지원하지 않는 입력 항목")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 토큰 무효, 이미 탈퇴함, 기존 토큰 재사용·재전송")
    @ApiResponse(responseCode = "409", description = "LAST_ADMIN_REQUIRED: 마지막 관리자 / CONCURRENT_MODIFICATION: 다른 요청이 먼저 비밀번호를 "
            + "바꿈. 아무것도 반영되지 않았다")
    @ApiResponse(responseCode = "429", description = "TOO_MANY_REQUESTS: 같은 사용자의 현재 비밀번호 불일치 15분 5회를 넘음(비밀번호 변경·현재 비밀번호 확인과 합산)",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @ApiResponse(responseCode = "503", description = "SERVICE_MAINTENANCE·SERVICE_STATUS_UNAVAILABLE: 점검 중 / RESOURCE_BUSY: 같은 사용자의 "
            + "다른 작업(CSV 적재 등)이 끝나지 않아 처리하지 못함. 아무것도 반영되지 않았다",
            headers = @Header(name = "Retry-After", description = "다시 시도할 수 있을 때까지의 초"))
    @PostMapping(SecurityConfig.WITHDRAWAL_PATH)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void withdraw(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody WithdrawalRequest request, HttpServletRequest http) {
        withdrawalService.withdraw(CurrentUser.id(jwt), CurrentUser.tokenVersion(jwt), request,
                RequestIdFilter.serverGeneratedRequestId(http).orElse(null));
    }
}
