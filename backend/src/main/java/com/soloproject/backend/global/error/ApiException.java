package com.soloproject.backend.global.error;

import java.util.List;

/** 업무 규칙 위반을 {@link ErrorCode}로 알리는 예외. GlobalExceptionHandler가 공통 형식으로 바꾼다. */
public final class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;
    private final transient List<ErrorResponse.FieldErrorDetail> errors;

    public ApiException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage());
    }

    public ApiException(ErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    private ApiException(ErrorCode errorCode, String message, List<ErrorResponse.FieldErrorDetail> errors) {
        super(message);
        this.errorCode = errorCode;
        this.errors = errors == null ? null : List.copyOf(errors);
    }

    /** 입력 검증 실패(400 INVALID_REQUEST)와 필드별 사유 */
    public static ApiException invalid(List<ErrorResponse.FieldErrorDetail> errors) {
        return new ApiException(ErrorCode.INVALID_REQUEST, ErrorCode.INVALID_REQUEST.defaultMessage(), errors);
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
}
