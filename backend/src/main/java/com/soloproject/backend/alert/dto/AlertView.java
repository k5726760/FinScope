package com.soloproject.backend.alert.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 알림 한 건 (API §6). 필드는 항상 모두 내보낸다(null 포함). {@code transactionDeleted}는 기존 계약 그대로 두고,
 * {@code transactionState}(2026-12-03 P6-7d 개선 WU-D)가 삭제·취소 매칭을 함께 나타낸다: transactionDeleted = true ⇔ DELETED.
 */
@Schema(name = "AlertView", description = "알림 (API §6)")
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AlertView(
        @Schema(description = "알림 ID", example = "31") long id,
        @Schema(description = "알림 종류", allowableValues = {"ANOMALY_DETECTED", "DAILY_BUDGET_EXCEEDED"}) String alertType,
        @Schema(description = "알림 기준일(KST)", example = "2019-09-22") LocalDate alertDate,
        @Schema(description = "표시용 고정 문구(최대 255자). 클라이언트는 이 값으로 분기하지 않는다") String message,
        @Schema(description = "연결 거래 ID. 예산 초과 알림은 null", nullable = true, example = "797") Long transactionId,
        @Schema(description = "유형별 payload", oneOf = {AlertPayloadView.Anomaly.class, AlertPayloadView.DailyBudget.class})
        AlertPayloadView payload,
        @Schema(description = "연결 거래가 소프트 삭제됐는지. 거래가 연결되지 않은 알림(예산 초과)은 null", nullable = true)
        Boolean transactionDeleted,
        @Schema(description = "연결 거래의 현재 상태(조회 시점, 알림 생성 당시가 아님). DELETED(소프트 삭제) > REFUNDED(취소 매칭, "
                + "exclusion_reason = REFUND_MATCHED) > ACTIVE 순으로 정한다. 거래가 연결되지 않은 알림(예산 초과)은 null",
                allowableValues = {"ACTIVE", "REFUNDED", "DELETED"}, nullable = true) String transactionState,
        @Schema(description = "읽음 여부") boolean isRead,
        @Schema(description = "생성 일시(KST, 초 단위 표시). 커서에는 쓰지 않는다", example = "2026-11-24T15:31:05+09:00")
        OffsetDateTime createdAt) {
}
