package com.soloproject.backend.global.error;

import java.util.List;

/** 업무 규칙 위반을 {@link ErrorCode}로 알리는 예외. GlobalExceptionHandler가 공통 형식으로 바꾼다. */
public final class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;
    private final transient List<ErrorResponse.FieldErrorDetail> errors;
    /** Retry-After 응답 헤더 값(초). 없으면 null (PX X1, API §1.3) */
    private final Long retryAfterSeconds;

    public ApiException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage());
    }

    public ApiException(ErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    private ApiException(ErrorCode errorCode, String message, List<ErrorResponse.FieldErrorDetail> errors) {
        this(errorCode, message, errors, null);
    }

    private ApiException(ErrorCode errorCode, String message, List<ErrorResponse.FieldErrorDetail> errors,
                         Long retryAfterSeconds) {
        super(message);
        this.errorCode = errorCode;
        this.errors = errors == null ? null : List.copyOf(errors);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /**
     * {@code Retry-After} 헤더를 함께 주는 오류 (PX X1, API §1.3). 지금은 503 RESOURCE_BUSY(5초)만 쓴다.
     * 기존 503 ANALYSIS_IN_PROGRESS에는 주지 않는다.
     */
    public static ApiException withRetryAfter(ErrorCode errorCode, long retryAfterSeconds) {
        return withRetryAfter(errorCode, errorCode.defaultMessage(), retryAfterSeconds);
    }

    /**
     * 사용자 안내 문구와 {@code Retry-After}를 함께 주는 오류 (PX X5, 2026-12-11 승인 A안). 코드·HTTP 상태·헤더 처리는 위와 같고 문구만 다르다.
     * 지금은 이메일 인증 메일 재요청의 사용자별 발급 한도(429)만 쓴다. 공통 요청 제한·X4 오류는 기본 문구 그대로다.
     */
    public static ApiException withRetryAfter(ErrorCode errorCode, String message, long retryAfterSeconds) {
        if (retryAfterSeconds < 0) {
            throw new IllegalArgumentException("retryAfterSeconds must not be negative");
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        return new ApiException(errorCode, message, null, retryAfterSeconds);
    }

    /**
     * 입력 검증 실패(400 INVALID_REQUEST)와 필드별 사유. 최상위 문구는 오류 유형으로 정한다(2026-12-03 P6-7d 개선 D1,
     * {@link InputErrorMessages#topMessage}). 유형이 없는 오류가 섞이면 기존 일반 문구 그대로다.
     */
    public static ApiException invalid(List<ErrorResponse.FieldErrorDetail> errors) {
        return new ApiException(ErrorCode.INVALID_REQUEST, InputErrorMessages.topMessage(errors), errors);
    }

    /** 분류된 입력 오류 하나 */
    public static ApiException invalid(ErrorResponse.FieldErrorDetail error) {
        return invalid(List.of(error));
    }

    /**
     * 이미 승인된 고유 최상위 문구를 유지하는 입력 오류(업로드 등, D1-b). 필드 오류의 사용자용 설명({@code errors[].message})은
     * 그 고유 문구와 같은 문장을 쓴다. code·field·reason은 기존과 같다.
     */
    public static ApiException invalidWithFieldMessage(String message, String field, String reason) {
        return new ApiException(ErrorCode.INVALID_REQUEST, message,
                List.of(new ErrorResponse.FieldErrorDetail(field, reason, message, null)));
    }

    public static ApiException invalid(String field, String reason) {
        return invalid(List.of(new ErrorResponse.FieldErrorDetail(field, reason)));
    }

    /** 입력 검증 실패에 사용자 표시용 message를 따로 준다. code·field·reason은 위와 같다 */
    public static ApiException invalid(String message, String field, String reason) {
        return new ApiException(ErrorCode.INVALID_REQUEST, message,
                List.of(new ErrorResponse.FieldErrorDetail(field, reason)));
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    /** 입력 검증 실패일 때만 값이 있다 */
    public List<ErrorResponse.FieldErrorDetail> errors() {
        return errors;
    }

    /** Retry-After 헤더 값(초). 없으면 null */
    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
