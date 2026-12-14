package com.soloproject.backend.income.dto;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code POST /api/v1/me/income-simulations} 요청의 문서용 모양 (API §5.4). 실제 파싱은 생략과 null을 구분하고 알 수 없는 필드를
 * 거부해야 하므로 {@code IncomeRequest.parse}가 JSON 트리로 한다. 이 레코드는 OpenAPI 문서에만 쓴다.
 */
@Schema(description = "그 밖의 필드(userId·currentBalance·balanceAsOf·payAmount·expectedMonthlyIncome·버전 포함)는 값이 null이어도 400. "
        + "payCycle·payday·payAnchorDate·workDays는 유형 전환 가정값(PX X12)이며 생략하면 현재 유형·일정",
        requiredProperties = {"requestedMonthlyIncome"})
public record IncomeSimulationRequest(
        @Schema(description = "변경할 월 소득(월 환산 금액, 필수, JSON 정수 0 ~ 999,999,999,999). 0원은 소득 중단, 현재 이하도 허용",
                example = "1400000") Long requestedMonthlyIncome,
        @Schema(description = "목표 저축액 0 ~ 999,999,999,999. 생략하면 프로필 값, 명시적 null이면 0", nullable = true, example = "300000")
        Long targetSavings,
        @Schema(description = "대상 소득 유형. 생략하면 현재 유형. 바꾸면 새 유형의 지급 일정 필드 필수(NONE·IRREGULAR는 없음). "
                + "현재 NONE·IRREGULAR에서 0보다 큰 월 소득이면 필수. NONE이면 월 소득 0만, IRREGULAR이면 확정 소득 0(월 소득은 예상 참고값)",
                allowableValues = {"MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE", "IRREGULAR"}, nullable = true) String payCycle,
        @Schema(description = "MONTHLY 지급일 1~28. 그 밖의 유형이면 null만 허용", nullable = true) Integer payday,
        @Schema(description = "BIWEEKLY·WEEKLY 기준 지급일. 그 밖의 유형이면 null만 허용", nullable = true) LocalDate payAnchorDate,
        @Schema(description = "DAILY 근무 요일 MON~SUN 1~7개(대문자, 중복·빈 배열 불가). 그 밖의 유형이면 null만 허용", nullable = true)
        List<String> workDays) {
}
