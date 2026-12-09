package com.soloproject.backend.income.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code POST /api/v1/me/income-simulations} 요청의 문서용 모양 (API §5.4). 실제 파싱은 생략과 null을 구분하고 알 수 없는 필드를
 * 거부해야 하므로 {@code IncomeRequest.parse}가 JSON 트리로 한다. 이 레코드는 OpenAPI 문서에만 쓴다.
 */
@Schema(description = "그 밖의 필드(userId·currentBalance·balanceAsOf·payCycle·payAmount·payday·payAnchorDate·버전 포함)는 값이 null이어도 400",
        requiredProperties = {"requestedMonthlyIncome"})
public record IncomeSimulationRequest(
        @Schema(description = "변경할 월 소득(월 환산 금액, 필수, JSON 정수 0 ~ 999,999,999,999). 0원은 소득 중단, 현재 이하도 허용",
                example = "1400000") Long requestedMonthlyIncome,
        @Schema(description = "목표 저축액 0 ~ 999,999,999,999. 생략하면 프로필 값, 명시적 null이면 0", nullable = true, example = "300000")
        Long targetSavings) {
}
