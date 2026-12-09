package com.soloproject.backend.global.money;

import com.soloproject.backend.global.error.InputErrorKind;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * 요청 DTO의 원 단위 금액 필드 전용: JSON 정수 토큰만 받는다(API §1.2). 2026-12-02 P6-7a 후속 승인.
 * <ul>
 *   <li>소수·지수 표기({@code 1.5}, {@code 100.0}, {@code 1e2})는 수학적으로 정수여도 거부한다. 잘라 내거나 반올림하지 않는다.</li>
 *   <li>문자열({@code "100"}, {@code ""})·불리언·배열·객체는 거부한다. 문자열을 숫자로 바꾸지 않는다.</li>
 *   <li>Long 범위를 넘는 정수는 파서가 거부한다.</li>
 *   <li>JSON {@code null}과 필드 생략은 이 클래스가 다루지 않는다(Jackson이 null로 넘기고 DTO의 Bean Validation·기본값 규칙이 정한다).
 *       범위(최솟값·최댓값)도 DTO의 Bean Validation이 검사한다.</li>
 * </ul>
 * 거부는 기존처럼 {@code 400 INVALID_REQUEST}다. 전역 Jackson 설정은 바꾸지 않는다.
 * 런웨이·급여 시뮬레이션·거래 수정의 {@code JsonNode} 엄격 파싱({@code isIntegralNumber()})과 같은 기준이다.
 * <p>
 * 2026-12-03 P6-7d 개선 WU-A: 거부할 때 유형을 실은 {@link InvalidAmountInputException}을 던진다.
 * 정수 토큰이 아니면 형식 오류, 정수 토큰이지만 Long 표현 범위를 넘으면 범위 오류다(값을 만들거나 자르지 않는다).
 * Long 범위 안의 업무상 최솟값·최댓값 위반은 기존처럼 DTO의 Bean Validation이 범위 오류로 판정한다. 허용·거부 집합은 바뀌지 않았다.
 */
public final class JsonIntegerAmountDeserializer extends ValueDeserializer<Long> {

    @Override
    public Long deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw new InvalidAmountInputException(p, InputErrorKind.FORMAT);
        }
        if (p.getNumberType() == JsonParser.NumberType.BIG_INTEGER) {
            throw new InvalidAmountInputException(p, InputErrorKind.RANGE);   // Long 밖: 값을 읽지 않는다
        }
        return p.getLongValue();
    }
}
