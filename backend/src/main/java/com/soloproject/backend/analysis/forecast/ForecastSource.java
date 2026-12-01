package com.soloproject.backend.analysis.forecast;

/**
 * 예측 결과를 실제로 만든 곳 (SPEC §1.4, API §5.1 {@code source}). 순서가 폴백 순서다.
 */
public enum ForecastSource {
    /** Analytics 실시간 결과 (정식 Python 예측) */
    ANALYTICS,
    /** {@code monthly_pattern_snapshots}에 저장된 이전 정식 예측 (같은 대상 월 또는 정확히 직전 대상 월) */
    SNAPSHOT,
    /** Core 자체 단순 평균 (고정·변동 구분 없는 전체 지출 일평균, 제한적 추정) */
    SIMPLE_AVERAGE
}
