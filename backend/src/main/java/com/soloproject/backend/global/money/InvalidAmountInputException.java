package com.soloproject.backend.global.money;

import com.soloproject.backend.global.error.InputErrorKind;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * {@link JsonIntegerAmountDeserializer}가 금액 토큰을 거부할 때 던지는 예외 (2026-12-03 P6-7d 개선 WU-A).
 * 오류 유형(형식·범위)을 함께 실어 {@code GlobalExceptionHandler}가 reason 문자열을 해석하지 않고 분류하게 한다.
 * Jackson이 속성 경로를 붙인다({@code getPath()}). 메시지는 로그·응답에 쓰지 않는 고정 문구이며 사용자 입력 원문을 담지 않는다.
 */
public final class InvalidAmountInputException extends MismatchedInputException {

    private static final long serialVersionUID = 1L;

    private final InputErrorKind kind;

    InvalidAmountInputException(JsonParser p, InputErrorKind kind) {
        super(p, kind == InputErrorKind.RANGE ? "amount integer is outside the supported range"
                : "amount must be a JSON integer", Long.class);
        this.kind = kind;
    }

    /** {@link InputErrorKind#FORMAT}(정수 토큰 아님) 또는 {@link InputErrorKind#RANGE}(Long 표현 범위 밖 정수) */
    public InputErrorKind kind() {
        return kind;
    }
}
