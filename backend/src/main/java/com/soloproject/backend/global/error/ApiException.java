package com.soloproject.backend.global.error;

/** 업무 규칙 위반을 {@link ErrorCode}로 알리는 예외. {@link GlobalExceptionHandler}가 공통 형식으로 바꾼다. */
public final class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    public ApiException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage());
    }

    public ApiException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
