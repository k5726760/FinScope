package com.soloproject.backend.forecast;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.forecast.dto.ForecastResponseView;
import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

/** 월 지출 예측 조회 (API §5.0·§5.1). 사용자 ID는 JWT sub에서만 얻는다. */
@Tag(name = "분석 결과", description = "예측 (API §5). 조회는 데이터를 바꾸지 않는다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class ForecastController {

    private final ForecastQueryService service;

    public ForecastController(ForecastQueryService service) {
        this.service = service;
    }

    @Operation(summary = "월 지출 예측 조회",
            description = "기준일은 프로필 balanceAsOf. source·degraded·lowConfidence·analysisIntegrity·forecastRefreshFailed로 품질을 표시한다. "
                    + "200은 결과가 있다는 뜻이며 분석이 완전히 정상이라는 보장이 아니다. 직전 달 스냅샷이면 predictedMonthlyExpense는 null")
    @ApiResponse(responseCode = "200", description = "예측 결과 (ANALYTICS / SNAPSHOT / SIMPLE_AVERAGE)")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: 인증 없음 또는 토큰 오류")
    @ApiResponse(responseCode = "409", description = "DATA_CHANGED: 계산 중 데이터가 바뀜. 다시 조회한다")
    @ApiResponse(responseCode = "422", description = "PROFILE_REQUIRED / INSUFFICIENT_TRANSACTION_DATA / AMOUNT_OUT_OF_RANGE")
    @ApiResponse(responseCode = "503", description = "ANALYSIS_IN_PROGRESS: 거래 분석이 아직 처리 중(장애 아님, Retry-After 없음). "
            + "ANALYTICS_UNAVAILABLE은 현재 구조에서 도달하지 않는 방어적 경로")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/forecast")
    public ForecastResponseView get(@AuthenticationPrincipal Jwt jwt) {
        return service.get(CurrentUser.id(jwt));
    }
}
