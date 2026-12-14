package com.soloproject.backend.runway.dto;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code POST /api/v1/me/runway/simulations} 요청의 문서용 모양 (API §5.3). 실제 파싱은 생략과 명시적 null을 구분하고 알 수 없는
 * 필드를 거부해야 하므로 {@code RunwayAssumptions.parse}가 JSON 트리로 한다. 이 레코드는 OpenAPI 문서에만 쓴다.
 */
@Schema(description = "바꿔 볼 값만 보낸다. 생략하면 저장된 프로필 값. 그 밖의 필드(targetSavings·balanceAsOf·userId·버전 포함)는 값이 null이어도 400")
public record RunwaySimulationRequest(
        @Schema(description = "가정 잔액 0 ~ 999,999,999,999. 명시적 null은 400", nullable = false) Long currentBalance,
        @Schema(description = "MONTHLY | BIWEEKLY | WEEKLY | DAILY | NONE | IRREGULAR. 바꾸면 새 주기의 지급 일정 필드 필수(NONE·IRREGULAR는 없음)",
                allowableValues = {"MONTHLY", "BIWEEKLY", "WEEKLY", "DAILY", "NONE", "IRREGULAR"})
        String payCycle,
        @Schema(description = "회당 급여 0 ~ 999,999,999,999(DAILY는 일급). 명시적 null은 400. NONE·IRREGULAR이면 0만 허용하고, 그 유형으로 "
                + "바꾸면 저장된 금액을 물려받지 않고 0") Long payAmount,
        @Schema(description = "MONTHLY 지급일 1~28. 그 밖의 주기면 null만 허용", nullable = true) Integer payday,
        @Schema(description = "BIWEEKLY·WEEKLY 기준 지급일(14일·7일 주기의 기준점). 그 밖의 주기면 null만 허용", nullable = true)
        LocalDate payAnchorDate,
        @Schema(description = "DAILY 근무 요일 MON~SUN 1~7개(대문자, 중복·빈 배열 불가). 그 밖의 주기면 null만 허용", nullable = true)
        List<String> workDays,
        @Schema(description = "IRREGULAR 예상 월 소득 0 ~ 999,999,999,999. IRREGULAR를 유지하며 생략하면 저장값, 명시적 null은 입력 안 함, "
                + "0은 0원. 다른 유형에서 IRREGULAR로 바꾸며 생략하면 null. 그 밖의 주기면 null만 허용. 런웨이 계산에는 넣지 않고 "
                + "expectedNetCashflow 참고값에만 쓴다", nullable = true) Long expectedMonthlyIncome) {
}
