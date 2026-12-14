package com.soloproject.backend.alert.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 알림 유형별 공개 payload (API §6). 저장 JSONB를 그대로 내보내지 않고 허용된 필드만 명시적으로 담는다.
 * 저장 payload의 {@code transaction_id}·{@code transacted_on}은 최상위 필드와 겹치므로 공개하지 않는다.
 * 이상 지출 알림의 {@code category}는 2026-12-03 P6-7d 개선 WU-D부터 알림 생성 당시 저장값을 공개한다(현재 거래 카테고리로 덮지 않음).
 */
public sealed interface AlertPayloadView permits AlertPayloadView.Anomaly, AlertPayloadView.DailyBudget {

    /**
     * {@code ANOMALY_DETECTED}: 저장 키 {@code amount_krw} → {@code amount}, {@code anomaly_score} → {@code anomalyScore},
     * {@code category} → {@code category}(저장 키가 없거나 null이면 null, WU-D)
     */
    @Schema(name = "AnomalyAlertPayload", description = "이상 지출 알림 payload")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Anomaly(
            @Schema(description = "거래 금액(원, 정수)", example = "176330") long amount,
            @Schema(description = "이상 점수(10진수 문자열). 점수가 없는 판정은 정상적인 null", example = "5.746",
                    nullable = true) String anomalyScore,
            @Schema(description = "알림 생성 당시 저장된 카테고리 코드(GET /api/v1/categories의 code). 현재 거래 카테고리가 아니다. "
                    + "저장값이 없는 과거 알림은 null", example = "Restaurants", nullable = true) String category)
            implements AlertPayloadView {
    }

    /**
     * {@code DAILY_BUDGET_EXCEEDED}: 저장 키와 같은 이름, {@code budget_basis} → {@code budgetBasis}(PX X12). 저장 키가 없는 기존
     * 알림은 {@code CONFIRMED}
     */
    @Schema(name = "DailyBudgetAlertPayload", description = "일일 예산 초과 알림 payload")
    record DailyBudget(
            @Schema(description = "그날 지출(원)", example = "152000") long spent,
            @Schema(description = "일일 예산(원)", example = "120000") long budget,
            @Schema(description = "초과액(원)", example = "32000") long over,
            @Schema(description = "예산 산정 근거: CONFIRMED(확정 소득 기준) | EXPECTED_INCOME(비정기 소득의 예상 월 소득 기준, 실제 지급이 "
                    + "보장된 금액이 아님). 근거가 저장되지 않은 기존 알림은 CONFIRMED",
                    allowableValues = {"CONFIRMED", "EXPECTED_INCOME"}, example = "CONFIRMED") String budgetBasis)
            implements AlertPayloadView {

        /** 확정 소득 기준 (X11까지의 형태) */
        public DailyBudget(long spent, long budget, long over) {
            this(spent, budget, over, "CONFIRMED");
        }
    }
}
