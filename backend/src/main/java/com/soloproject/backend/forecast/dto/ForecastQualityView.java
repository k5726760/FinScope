package com.soloproject.backend.forecast.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 공통 예측 품질 객체 (API §5.0, 2026-12-01 P6-0 결정 ④). 런웨이·런웨이 시뮬레이션·급여 시뮬레이션 응답의 {@code forecast}에 같은
 * 모양으로 들어간다(P6-3·6-4). 예측 응답(§5.1)은 같은 필드를 최상위에 가진다. 필드는 생략하지 않는다.
 */
@Schema(description = "예측 품질 (API §5.0). 200은 결과가 있다는 뜻이며 분석이 완전히 정상이라는 보장이 아니다")
public record ForecastQualityView(
        @Schema(description = "ANALYTICS | SNAPSHOT | SIMPLE_AVERAGE", allowableValues = {"ANALYTICS", "SNAPSHOT", "SIMPLE_AVERAGE"})
        String source,
        @Schema(description = "폴백 이유. ANALYTICS면 null", allowableValues = {"ANALYTICS_OUTAGE", "INPUT_LIMIT"}, nullable = true)
        String fallbackReason,
        @Schema(description = "실시간 분석 결과가 아님(폴백)") boolean degraded,
        @Schema(description = "데이터 품질이 낮음. degraded와 다른 뜻") boolean lowConfidence,
        @Schema(description = "일평균 범위", allowableValues = {"VARIABLE_ONLY", "TOTAL_EXPENSE"}) String dailyAverageScope,
        @Schema(description = "요청 대상 월(balanceAsOf가 속한 달)", example = "2019-10") String targetMonth,
        @Schema(description = "결과가 실제로 예측한 대상 월", example = "2019-10") String resultTargetMonth,
        @Schema(description = "직전 달 스냅샷을 썼을 때 그 대상 월, 같은 달이면 null", nullable = true) String snapshotMonth,
        @Schema(description = "결과를 만든 기준일") LocalDate dataAsOfDate,
        @Schema(description = "스냅샷 생성 시각. SNAPSHOT이 아니면 null", nullable = true) OffsetDateTime generatedAt,
        @Schema(description = "이번 조회에서 결과를 만든 시각") OffsetDateTime computedAt,
        @Schema(description = "OK | UNRESOLVED(해결되지 않은 분석 실패 있음, 확정 예측으로 쓰지 않음)", allowableValues = {"OK", "UNRESOLVED"})
        String analysisIntegrity,
        @Schema(description = "저장된 예측(스냅샷) 갱신 실패 상태. 이번 실시간 분석 성공 여부와 별개") boolean forecastRefreshFailed) {
}
