package com.soloproject.backend.budget;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.budget.dto.DailyBudgetView;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

/** 일일 예산 조회 (API §5.8, P7-B). 사용자 ID는 JWT sub에서만 얻는다. 저장·이벤트 없음 */
@Tag(name = "분석 결과", description = "예측 (API §5). 조회는 데이터를 바꾸지 않는다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class DailyBudgetController {

    private final DailyBudgetService service;

    public DailyBudgetController(DailyBudgetService service) {
        this.service = service;
    }

    @Operation(summary = "일일 예산과 최근 7일 변동비",
            description = "예산 초과 알림(SPEC §3.F)과 같은 예산·날짜 범위[analysisDate − 6일, analysisDate]·변동비 기준. analysisDate는 "
                    + "프로필 잔액 기준일이며 today와 다를 수 있다. remaining 음수 = 초과액, exceeded는 알림 조건과 같다(예산 0이면 false)")
    @ApiResponse(responseCode = "200", description = "일일 예산")
    @ApiResponse(responseCode = "409", description = "DATA_CHANGED: 계산 중 데이터가 바뀜. 다시 조회한다")
    @ApiResponse(responseCode = "422", description = "PROFILE_REQUIRED / INSUFFICIENT_TRANSACTION_DATA / AMOUNT_OUT_OF_RANGE")
    @ApiResponse(responseCode = "503", description = "ANALYSIS_IN_PROGRESS: 거래 분석이 아직 처리 중(장애 아님, Retry-After 없음)")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자")
    @GetMapping("/api/v1/me/budget/daily")
    public DailyBudgetView daily(@AuthenticationPrincipal Jwt jwt) {
        return service.daily(CurrentUser.id(jwt));
    }
}
