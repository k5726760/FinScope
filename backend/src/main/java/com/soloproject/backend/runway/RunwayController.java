package com.soloproject.backend.runway;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.runway.dto.RunwayResponseView;
import com.soloproject.backend.runway.dto.RunwaySimulationRequest;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import tools.jackson.databind.JsonNode;

/** 런웨이 조회·가정값 시뮬레이션 (API §5.2·§5.3). 사용자 ID는 JWT sub에서만 얻는다. */
@Tag(name = "분석 결과", description = "예측 (API §5). 조회는 데이터를 바꾸지 않는다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class RunwayController {

    private final RunwayService service;

    public RunwayController(RunwayService service) {
        this.service = service;
    }

    @Operation(summary = "저장된 프로필로 런웨이 계산",
            description = "60개 달력 월 일자별 시뮬레이션(SPEC §3.D). forecast는 계산에 쓴 예측의 품질(API §5.0). 저장·이벤트 없음")
    @ApiResponse(responseCode = "200", description = "런웨이 결과")
    @ApiResponse(responseCode = "409", description = "DATA_CHANGED: 계산 중 데이터(프로필 버전·기준일 포함)가 바뀜. 다시 조회한다")
    @ApiResponse(responseCode = "422", description = "PROFILE_REQUIRED / INSUFFICIENT_TRANSACTION_DATA / AMOUNT_OUT_OF_RANGE")
    @ApiResponse(responseCode = "503", description = "ANALYSIS_IN_PROGRESS: 거래 분석이 아직 처리 중(장애 아님, Retry-After 없음)")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @GetMapping("/api/v1/me/runway")
    public RunwayResponseView runway(@AuthenticationPrincipal Jwt jwt) {
        return service.runway(CurrentUser.id(jwt));
    }

    @Operation(summary = "가정값으로 런웨이 계산 (저장 안 함)",
            description = "currentBalance·payCycle·payAmount·payday·payAnchorDate·workDays·expectedMonthlyIncome 중 바꿀 값만 보낸다. "
                    + "{}는 GET /runway와 같다. 가정값은 잔액·급여에만 적용하며 소비 예측은 현재 데이터의 결과 그대로다. "
                    + "예상 월 소득(IRREGULAR)은 확정 소득이 아니라 런웨이 계산에 넣지 않고 expectedNetCashflow 참고값에만 쓴다")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = RunwaySimulationRequest.class)))
    @ApiResponse(responseCode = "200", description = "런웨이 결과 (GET /runway와 같은 모양)")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: 본문 형식, 허용되지 않은 필드(null 값 포함), 범위, 급여 주기 조합")
    @ApiResponse(responseCode = "409", description = "DATA_CHANGED")
    @ApiResponse(responseCode = "422", description = "PROFILE_REQUIRED / INSUFFICIENT_TRANSACTION_DATA / AMOUNT_OUT_OF_RANGE")
    @ApiResponse(responseCode = "503", description = "ANALYSIS_IN_PROGRESS")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자 (PX X6). 인증 후에는 같은 JWT로 바로 이용할 수 있다")
    @PostMapping("/api/v1/me/runway/simulations")
    public RunwayResponseView simulate(@AuthenticationPrincipal Jwt jwt,
                                       @RequestBody(required = false) JsonNode body) {
        long userId = CurrentUser.id(jwt);
        RunwayAssumptions assumptions = RunwayAssumptions.parse(body);   // 형식 오류는 분석을 부르기 전에 400
        return service.simulate(userId, assumptions);
    }
}
