package com.soloproject.backend.outbox;

/** 분석 파이프라인 단계 이벤트 (SPEC §3.0). 이 세 가지만 쓴다. */
public enum OutboxEventType {
    ClassificationRequested,
    AnomalyCheckRequested,
    ForecastRequested
}
