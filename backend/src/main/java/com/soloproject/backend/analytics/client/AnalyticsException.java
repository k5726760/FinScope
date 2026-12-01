package com.soloproject.backend.analytics.client;

import java.util.List;

/**
 * Analytics 호출 실패. 메시지에는 경로·분류·상태 코드·오류 코드·필드 경로만 넣고 응답 본문·Python 메시지·토큰·거래 설명은 넣지 않는다 (AGENTS §5).
 * <p>
 * {@link #httpAttempts()}는 이 호출에서 실제로 보낸 HTTP 요청 수다. 서킷 차단({@link CircuitOpen})이어도 1 이상이면
 * 앞선 실제 실패가 있었다는 뜻이다(첫 시도가 실패해 서킷이 열리고 재시도가 차단된 경우).
 */
public abstract sealed class AnalyticsException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final AnalyticsFailureKind kind;
    private final String endpoint;
    private final String requestId;
    private int httpAttempts;

    AnalyticsException(AnalyticsFailureKind kind, String endpoint, String requestId, String detail, Throwable cause) {
        super(kind + " " + endpoint + (detail == null ? "" : " (" + detail + ")") + " requestId=" + requestId, cause);
        this.kind = kind;
        this.endpoint = endpoint;
        this.requestId = requestId;
    }

    public AnalyticsFailureKind kind() {
        return kind;
    }

    public String endpoint() {
        return endpoint;
    }

    public String requestId() {
        return requestId;
    }

    public int httpAttempts() {
        return httpAttempts;
    }

    void recordAttempts(int attempts) {
        this.httpAttempts = attempts;
    }

    /** 일시적 장애: 연결 실패·타임아웃·5xx. 재시도 대상이고 서킷 실패로 센다. */
    public static final class Unavailable extends AnalyticsException {
        private static final long serialVersionUID = 1L;
        private final Integer httpStatus;

        public Unavailable(AnalyticsFailureKind kind, String endpoint, String requestId, Integer httpStatus,
                           Throwable cause) {
            super(kind, endpoint, requestId, httpStatus == null ? null : "status=" + httpStatus, cause);
            if (!kind.transientFailure()) {
                throw new IllegalArgumentException("not a transient kind: " + kind);
            }
            this.httpStatus = httpStatus;
        }

        /** 5xx이면 상태 코드, 연결 실패·타임아웃이면 null */
        public Integer httpStatus() {
            return httpStatus;
        }
    }

    /** 서킷이 열려 HTTP를 보내지 않았다. {@link #lastFailure()}는 같은 호출에서 앞서 실패한 시도(없으면 null). */
    public static final class CircuitOpen extends AnalyticsException {
        private static final long serialVersionUID = 1L;
        private final transient Unavailable lastFailure;

        public CircuitOpen(String endpoint, String requestId, Unavailable lastFailure, Throwable cause) {
            super(AnalyticsFailureKind.CIRCUIT_OPEN, endpoint, requestId,
                    lastFailure == null ? "no request sent" : "previous attempt " + lastFailure.kind(), cause);
            this.lastFailure = lastFailure;
        }

        public Unavailable lastFailure() {
            return lastFailure;
        }
    }

    /**
     * Analytics가 공통 오류 형식으로 거부했다: 400 INVALID_REQUEST, 401 UNAUTHORIZED, 422 INSUFFICIENT_TRANSACTION_DATA.
     * {@link #errorFields()}는 400의 {@code errors[].field}만 담는다(사유·메시지는 담지 않음).
     */
    public static final class Rejected extends AnalyticsException {
        private static final long serialVersionUID = 1L;
        private final int httpStatus;
        private final String errorCode;
        private final transient List<String> errorFields;

        public Rejected(AnalyticsFailureKind kind, String endpoint, String requestId, int httpStatus, String errorCode,
                        List<String> errorFields) {
            super(kind, endpoint, requestId, "status=" + httpStatus + " code=" + errorCode, null);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.errorFields = List.copyOf(errorFields);
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String errorCode() {
            return errorCode;
        }

        public List<String> errorFields() {
            return errorFields;
        }
    }

    /** 응답이 내부 계약과 다르다. 재시도하지 않는다 (N5: relay는 즉시 DEAD). */
    public static final class ContractViolation extends AnalyticsException {
        private static final long serialVersionUID = 1L;
        private final Integer httpStatus;
        private final String violation;

        public ContractViolation(String endpoint, String requestId, Integer httpStatus, String violation,
                                 Throwable cause) {
            super(AnalyticsFailureKind.CONTRACT_VIOLATION, endpoint, requestId,
                    (httpStatus == null ? "" : "status=" + httpStatus + " ") + violation, cause);
            this.httpStatus = httpStatus;
            this.violation = violation;
        }

        public Integer httpStatus() {
            return httpStatus;
        }

        /** 위반 내용 (필드 경로와 규칙만, 값은 담지 않음) */
        public String violation() {
            return violation;
        }
    }

    /**
     * 호출 방법 오류. HTTP를 보내지 않았고 서킷 통계와 무관하다.
     * 호출자는 메시지가 아니라 {@link #reason()}으로 구분한다 (P5 K4).
     */
    public static final class Usage extends AnalyticsException {
        private static final long serialVersionUID = 1L;
        private final UsageReason reason;

        public Usage(UsageReason reason, String endpoint, String requestId, String detail) {
            super(AnalyticsFailureKind.USAGE_ERROR, endpoint, requestId, reason + ": " + detail, null);
            this.reason = reason;
        }

        public UsageReason reason() {
            return reason;
        }
    }

    /** {@link Usage}의 원인. 지금 발생 경로는 이 네 가지뿐이다. */
    public enum UsageReason {
        /** base-url 또는 내부 토큰이 비어 있음 (설정을 고치면 회복) */
        NOT_CONFIGURED,
        /** DB 트랜잭션(읽기 전용 포함) 안에서 호출 (Core 버그) */
        TRANSACTION_ACTIVE,
        /** request_id가 형식에 맞지 않음 (Core 버그) */
        INVALID_REQUEST_ID,
        /** 요청 건수 한도(targets 200, baseline 5,000) 초과 (Core 분할 버그) */
        REQUEST_LIMIT_EXCEEDED
    }
}
