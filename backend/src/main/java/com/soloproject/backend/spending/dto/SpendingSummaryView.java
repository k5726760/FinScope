package com.soloproject.backend.spending.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 소비 요약 (API §5.6, SPEC §3.G). 금액은 원 단위 정수, 비중은 백분율 10진수 문자열(소수 둘째 자리 HALF_UP, 합이 100이 아닐 수 있다).
 * 모든 값은 한 DB 시점(REPEATABLE READ 읽기 전용 트랜잭션)에서 나온다.
 */
@Schema(name = "SpendingSummary", description = "선택 기간 소비 요약과 종료 월 포함 최근 6개월 추이 (API §5.6)")
public record SpendingSummaryView(
        @Schema(description = "요청 기간 값") String period,
        @Schema(description = "집계 시작일(포함), 서버 KST 기준") LocalDate from,
        @Schema(description = "집계 종료일(포함), 서버 KST 기준") LocalDate to,
        @Schema(description = "서버 KST 오늘") LocalDate today,
        @Schema(description = "소비 지출 합계: 지출·일반 거래·집계 포함(카드대금·취소·환불 원거래·삭제 제외), 이상 지출·미분류 포함") long totalSpent,
        long fixedSpent, long variableSpent, long unclassifiedSpent,
        @Schema(description = "totalSpent 중 이상 지출 합계") long anomalySpent,
        int anomalyCount,
        @Schema(description = "수입 합계: 수입·집계 포함(카드대금 입금·삭제 제외)") long incomeTotal,
        @Schema(description = "incomeTotal − totalSpent (음수 허용)") long netAmount,
        @Schema(description = "카테고리별 소비 (금액 내림차순, 같으면 코드 오름차순, 전체 카테고리)") List<CategoryItem> categories,
        @Schema(description = "종료 월 포함 최근 6개월 월별 소비. 선택 기간과 다른 범위다(기간이 짧아도 항상 6개)") List<MonthItem> monthlyTrend,
        @Schema(description = "기간 안의 관측 일수(완료된 CSV 수집 기간 ∪ 수동 거래일)") int observedDays,
        @Schema(description = "기간 일수") int periodDays,
        @Schema(description = "분류·이상 판정이 진행 중이면 true: 고정·변동·미분류·이상 지출 값이 바뀔 수 있다") boolean analysisPending,
        @Schema(description = "OK | UNRESOLVED(해결되지 않은 분석 실패)", allowableValues = {"OK", "UNRESOLVED"}) String analysisIntegrity,
        Instant computedAt) {

    @Schema(name = "SpendingCategory")
    public record CategoryItem(String category,
                               @Schema(description = "한국어 표시명. 표준 코드가 아니면 null", nullable = true) String displayName,
                               long amount,
                               @Schema(description = "totalSpent 대비 백분율 문자열(소수 2자리)", example = "24.00") String share,
                               int count) {
    }

    @Schema(name = "SpendingMonth")
    public record MonthItem(@Schema(example = "2026-12") String month, long totalSpent,
                            @Schema(description = "아직 끝나지 않은 달(이번 달)이면 true") boolean partial) {
    }
}
