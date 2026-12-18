package com.soloproject.backend.spending;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.openapi.OpenApiConfig;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.spending.dto.SpendingAnomalyPage;
import com.soloproject.backend.spending.dto.SpendingSummaryView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** 소비 요약·이상 지출 목록 (API §5.6·§5.7, P7-B). 사용자 ID는 JWT sub에서만 얻는다. 조회는 데이터를 바꾸지 않는다 */
@Tag(name = "소비 분석", description = "원장 그대로의 소비 집계 (API §5.6·§5.7). 조회는 데이터를 바꾸지 않는다")
@SecurityRequirement(name = OpenApiConfig.BEARER)
@RestController
public class SpendingController {

    private static final String PERIOD_DESCRIPTION = "조회 기간. 서버 KST 오늘 기준 달력 월: THIS_MONTH [이번 달 1일, 오늘], "
            + "LAST_MONTH [지난달 1일, 말일], LAST_3_MONTHS [2개월 전 달 1일, 오늘], LAST_6_MONTHS [5개월 전 달 1일, 오늘]";

    private final SpendingService service;

    public SpendingController(SpendingService service) {
        this.service = service;
    }

    @Operation(summary = "기간별 소비 요약",
            description = "소비 지출(카드대금·취소·환불 원거래·삭제 제외, 이상 지출·미분류 포함)·수입·차이·카테고리별 금액과 비중, "
                    + "종료 월 포함 최근 6개월 추이. 거래 목록의 검색·카테고리 필터와 무관한 기간 합계다. 예측을 쓰지 않아 프로필이 없어도 200")
    @ApiResponse(responseCode = "200", description = "소비 요약")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: period 누락·지원하지 않는 값")
    @ApiResponse(responseCode = "422", description = "AMOUNT_OUT_OF_RANGE: 합계가 안전 정수 범위를 넘음")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자")
    @GetMapping("/api/v1/me/spending/summary")
    public SpendingSummaryView summary(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = PERIOD_DESCRIPTION, required = true, schema = @Schema(allowableValues = {"THIS_MONTH",
                    "LAST_MONTH", "LAST_3_MONTHS", "LAST_6_MONTHS"})) @RequestParam(required = false) String period) {
        SpendingPeriod p = SpendingPeriod.parse(period);
        return service.summary(CurrentUser.id(jwt), p);
    }

    @Operation(summary = "기간별 이상 지출 목록 (커서 페이지네이션)",
            description = "정렬: 거래일 내림차순, 같은 날은 id 내림차순. 항목마다 같은 카테고리 최근 12개월 평소 지출 평균과 증가 금액을 준다. "
                    + "분석 대기·미해결 실패·표본 부족·판정과 기준 불일치면 baselineStatus로 사유를 알리고 기준값은 null(0으로 바꾸지 않음)")
    @ApiResponse(responseCode = "200", description = "items, nextCursor(마지막 페이지면 null), hasNext")
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST: period 누락·지원하지 않는 값, limit 범위 밖, 잘못된 cursor")
    @ApiResponse(responseCode = "403", description = "EMAIL_NOT_VERIFIED: 이메일 인증을 마치지 않은 사용자")
    @GetMapping("/api/v1/me/spending/anomalies")
    public SpendingAnomalyPage anomalies(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = PERIOD_DESCRIPTION, required = true, schema = @Schema(allowableValues = {"THIS_MONTH",
                    "LAST_MONTH", "LAST_3_MONTHS", "LAST_6_MONTHS"})) @RequestParam(required = false) String period,
            @Parameter(description = "페이지 크기 1~100", example = "20") @RequestParam(defaultValue = "20")
            @Min(value = 1, message = "must be between 1 and 100") @Max(value = 100, message = "must be between 1 and 100") int limit,
            @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 비운다") @RequestParam(required = false) String cursor) {
        SpendingPeriod p = SpendingPeriod.parse(period);
        return service.anomalies(CurrentUser.id(jwt), p, limit, cursor);
    }
}
