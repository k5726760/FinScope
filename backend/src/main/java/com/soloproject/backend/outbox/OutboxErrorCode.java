package com.soloproject.backend.outbox;

import java.util.Optional;

/**
 * {@code outbox_events.last_error}에 쓰는 고정 오류 코드 (P5 K5·K11·N5).
 * 저장 형식은 {@code CODE} 또는 {@code CODE:메타데이터}이고 메타데이터는 HTTP 상태·SQLSTATE·사전에 정의한 규칙만 담는다.
 * <ul>
 *   <li>{@link #permanent()}: 다시 해도 같은 결과라 즉시 DEAD.</li>
 *   <li>{@link #autoRecoverable()}: 5-8 복구 스윕이 자동으로 다시 실행해도 되는가(비일시적 오류는 제외).</li>
 * </ul>
 */
public enum OutboxErrorCode {

    // ---------------------------------------------------------------- 일반 실패 (retry_count +1, 백오프, 5번째에 DEAD)
    CONNECTION_FAILURE(false, true),
    TIMEOUT(false, true),
    SERVER_ERROR(false, true),
    UNAUTHORIZED(false, true),
    USAGE_NOT_CONFIGURED(false, true),
    DB_ERROR(false, true),
    /** 처리 중 선점이 만료됨(작업자 정지·잠금 대기 등). 같은 토큰을 아직 가진 경우에만 기록 */
    LEASE_EXPIRED(false, true),
    /** 선점 연장 상한(최초 선점 + lease-cap)에 닿음 */
    LEASE_CAP_EXCEEDED(false, true),
    /** 분류되지 않은 예외. 성공으로 처리하지 않고 일반 실패로 센다. 자동 복구는 하지 않는다 */
    UNEXPECTED_ERROR(false, false),

    // ---------------------------------------------------------------- 즉시 DEAD (retry_count +1)
    INVALID_REQUEST(true, false),
    CONTRACT_VIOLATION(true, false),
    USAGE_TRANSACTION_ACTIVE(true, false),
    USAGE_INVALID_REQUEST_ID(true, false),
    USAGE_REQUEST_LIMIT(true, false),
    FORECAST_OUT_OF_RANGE(true, false),
    /** 버전 불일치 재예약 한도 초과. 그 뒤의 변경이 자기 파이프라인을 남겼을 수 있어 자동 복구 대상이다 */
    VERSION_MISMATCH_LIMIT(true, true),
    /** 페이로드의 relay 메타데이터({@code _relay})가 잘못됨 */
    RELAY_METADATA_INVALID(true, false),
    /**
     * 업무 페이로드가 손상됨: 알 수 없는 trigger, 필수 필드 누락, 잘못된 타입, 복원할 수 없는 값 (P5 K3).
     * 다시 해도 같으므로 즉시 DEAD, 자동 복구 대상 아님. 메타데이터는 단계 이름 + 고정 규칙 문구만.
     */
    PAYLOAD_INVALID(true, false),
    /**
     * 필요한 입력 전체를 보존하면서 처리 한도에 맞출 수 없음(임의로 자르지 않는다, P5 K3). 즉시 DEAD, 자동 복구 대상 아님.
     * 데이터·설정을 바꾼 뒤의 수동 복구는 운영 정책으로 다룬다. 대상 하나의 기준 분포 초과(BASELINE_TOO_LARGE)는
     * 이벤트 실패가 아니라 그 거래의 업무 결과라 이 코드를 쓰지 않는다.
     */
    INPUT_TOO_LARGE(true, false),

    // ---------------------------------------------------------------- 선점 단계에서 DEAD
    /** 만료된 선점을 다시 선점하면서 실패 횟수가 한도에 닿음 */
    LEASE_EXPIRED_LIMIT(true, true),

    // ---------------------------------------------------------------- 실패가 아님 (retry_count 그대로)
    /** 서킷 OPEN으로 HTTP를 보내지 않고 반납 */
    CIRCUIT_OPEN(false, true);

    private final boolean permanent;
    private final boolean autoRecoverable;

    OutboxErrorCode(boolean permanent, boolean autoRecoverable) {
        this.permanent = permanent;
        this.autoRecoverable = autoRecoverable;
    }

    public boolean permanent() {
        return permanent;
    }

    public boolean autoRecoverable() {
        return autoRecoverable;
    }

    /** 저장된 {@code last_error}의 첫 코드 부분으로 되찾는다. 모르는 값이면 empty */
    public static Optional<OutboxErrorCode> fromStored(String lastError) {
        if (lastError == null || lastError.isBlank()) {
            return Optional.empty();
        }
        int colon = lastError.indexOf(':');
        String head = colon < 0 ? lastError : lastError.substring(0, colon);
        try {
            return Optional.of(valueOf(head));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
