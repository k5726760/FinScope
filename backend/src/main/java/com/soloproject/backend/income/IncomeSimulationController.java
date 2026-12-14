package com.soloproject.backend.income;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.income.dto.IncomeSimulationRequest;
import com.soloproject.backend.income.dto.IncomeSimulationResponseView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import tools.jackson.databind.JsonNode;

/**
 * 소득 증가·유지·감소·중단 시뮬레이션 (API §5.4, 2026-12-03 P6-7d 개선 WU-C). 이전 {@code POST /api/v1/me/salary-simulations}
 * (급여 인상 전용)를 대체한다. 사용자 ID는 JWT sub에서만 얻는다. 저장하지 않는다.
 */
@Tag(name = "분석 결과", description = "예측 (API §5). 조회는 데이터를 바꾸지 않는다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class IncomeSimulationController {

    private final IncomeSimulationService service;

    public IncomeSimulationController(IncomeSimulationService service) {
        this.service = service;
    }

    @Operation(summary = "소득 변화 시뮬레이션 (저장 안 함)",
            description = "변경할 월 소득(증가·유지·감소·0원 중단)으로 현금흐름·저축·추가 예산·필요 지출 감소액과 런웨이를 다시 계산한다. "
                    + "현금흐름 판단은 유효 환산 월 소득 E(회당 지급액을 다시 환산한 값) 기준이다. "
                    + "잔액·기준일·소비 예측은 현재 값 그대로이고 새 소득은 계산 기간 끝까지 계속 적용된다. "
                    + "payCycle·payday·payAnchorDate·workDays로 소득 유형 전환을 가정할 수 있다(생략하면 현재 유형·일정, 저장하지 않음). "
                    + "대상 유형이 IRREGULAR이면 확정 소득 E = 0이고 요청 월 소득은 expectedMonthlyIncome 참고값으로만 돌려준다")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = IncomeSimulationRequest.class)))
    @ApiResponse(responseCode = "200", description = "소득 시뮬레이션 결과")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 본문 형식·허용되지 않은 필드(null 값 포함)·필수 누락·범위·소득 유형 조합 "
            + "(현재 NONE·IRREGULAR에서 payCycle 없이 0보다 큰 월 소득, 대상 NONE에서 0보다 큰 월 소득 포함)")
    @ApiResponse(responseCode = "409", description = "DATA_CHANGED: 계산 중 데이터(프로필 버전·기준일 포함)가 바뀜")
    @ApiResponse(responseCode = "422", description = "PROFILE_REQUIRED / INSUFFICIENT_TRANSACTION_DATA / AMOUNT_OUT_OF_RANGE")
    @ApiResponse(responseCode = "503", description = "ANALYSIS_IN_PROGRESS: 거래 분석이 아직 완료되지 않음(장애 아님, Retry-After 없음)")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PostMapping("/api/v1/me/income-simulations")
    public IncomeSimulationResponseView simulate(@AuthenticationPrincipal Jwt jwt,
                                                 @RequestBody(required = false) JsonNode body) {
        long userId = CurrentUser.id(jwt);
        IncomeRequest request = IncomeRequest.parse(body);   // 형식 오류는 분석을 부르기 전에 400
        return service.simulate(userId, request);
    }
}
