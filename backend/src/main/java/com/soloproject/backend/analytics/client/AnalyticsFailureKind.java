package com.soloproject.backend.analytics.client;

/**
 * Analytics 호출 실패 분류 (SPEC §1.4, API §7.1, P5 Q4·Q9·N5). 호출자(relay·ForecastProvider)는 이 값으로 처리를 나눈다.
 * <ul>
 *   <li>{@link #transientFailure()}: 일시적 장애. 클라이언트가 1회 재시도하고 서킷 실패로 센다.</li>
 *   <li>그 밖은 재시도하지 않고 서킷 통계에 넣지 않는다(성공·실패 어느 쪽에도 세지 않음).</li>
 * </ul>
 */
public enum AnalyticsFailureKind {

    /** 연결 실패(거부·초기화·DNS 등) */
    CONNECTION_FAILURE(true),
    /** 연결 또는 응답 타임아웃 */
    TIMEOUT(true),
    /** HTTP 5xx (본문이 없거나 JSON이 아니어도 같다) */
    SERVER_ERROR(true),
    /** 서킷 OPEN·HALF_OPEN 허용 초과로 HTTP를 보내지 않음 */
    CIRCUIT_OPEN(false),
    /** HTTP 400 INVALID_REQUEST: Core가 계약과 다른 요청을 보냄 (Core 버그) */
    INVALID_REQUEST(false),
    /** HTTP 401 UNAUTHORIZED: 내부 토큰 설정 오류 */
    UNAUTHORIZED(false),
    /** HTTP 422 INSUFFICIENT_TRANSACTION_DATA: 업무 결과 (예측만) */
    INSUFFICIENT_TRANSACTION_DATA(false),
    /** 응답이 내부 계약과 다름 (형식·필드·버전·ID·상태 코드 불일치, 예상하지 않은 상태 코드) */
    CONTRACT_VIOLATION(false),
    /** 호출 방법 오류: 트랜잭션 안 호출, 설정 누락, 요청 한도 초과 (HTTP를 보내지 않음) */
    USAGE_ERROR(false);

    private final boolean transientFailure;

    AnalyticsFailureKind(boolean transientFailure) {
        this.transientFailure = transientFailure;
    }

    public boolean transientFailure() {
        return transientFailure;
    }
}
