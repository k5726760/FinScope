package com.soloproject.backend.global.error;

/**
 * 입력 검증 오류 유형 (2026-12-03 P6-7d 개선 WU-A, 결정 D1). 응답 JSON에는 나가지 않고 최상위 {@code message}를 정하는 데만 쓴다.
 * <p>
 * 유형은 오류를 만드는 곳에서 실제 검증 종류(예외 타입·제약 어노테이션·파서의 분기)로 정한다. 기존 {@code reason} 문자열을 해석하지 않는다.
 * 유형을 정할 수 없는 오류는 유형 없음({@code null})으로 두고 기존 일반 문구를 쓴다.
 */
public enum InputErrorKind {

    /** 정수 토큰이 아님, 날짜 형식 아님, 타입이 다름, 형식 규칙 위반 */
    FORMAT("입력 형식이 올바르지 않습니다."),
    /** 업무상 최솟값·최댓값, 길이·바이트 한도, 날짜 허용 범위 밖, Long 표현 범위 밖 */
    RANGE("입력값이 허용 범위를 벗어났습니다."),
    /** 필수값 누락(생략·null·빈 문자열·공백만) */
    REQUIRED("필수 입력값이 누락되었습니다. 다시 입력해 주세요."),
    /** 이 요청에서 받지 않는 필드 */
    UNSUPPORTED_FIELD("지원하지 않는 입력 항목입니다."),
    /** 허용 목록 밖의 값, 이 조합에서 넣을 수 없는 값 */
    UNSUPPORTED_VALUE("지원하지 않는 입력값입니다.");

    /** 실제 JSON 문법 오류의 최상위 문구 (errors 없음, 기존과 같음) */
    public static final String SYNTAX_MESSAGE = "요청 본문을 읽을 수 없습니다.";
    /** 서로 다른 유형이 함께 있을 때의 최상위 문구 */
    public static final String MIXED_MESSAGE = "입력값을 확인해 주세요.";

    private final String topMessage;

    InputErrorKind(String topMessage) {
        this.topMessage = topMessage;
    }

    public String topMessage() {
        return topMessage;
    }
}
