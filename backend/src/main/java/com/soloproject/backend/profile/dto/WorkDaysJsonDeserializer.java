package com.soloproject.backend.profile.dto;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * 프로필 요청의 {@code workDays} 전용 (PX X11, API §9.5): JSON 배열이고 모든 요소가 JSON 문자열일 때만 읽는다.
 * <ul>
 *   <li>배열이 아닌 값(문자열 하나·숫자·객체·불리언)과 문자열이 아닌 요소(null·숫자·불리언·배열·객체)는 기존 형식 오류 계약
 *       ({@link MismatchedInputException} → {@code 400 INVALID_REQUEST}, 유형 FORMAT)이다. 숫자를 문자열로 바꾸지 않는다.</li>
 *   <li>문자열 값은 그대로 넘긴다. 대문자 변환·중복 제거를 하지 않으며, 목록 밖 값·중복·빈 배열 판정은 서비스가 한다
 *       (지원하지 않는 값 오류).</li>
 *   <li>JSON {@code null}과 필드 생략은 이 클래스가 다루지 않는다(Jackson이 null로 넘긴다).</li>
 * </ul>
 * 예외 문구는 고정 문구이며 사용자 입력 원문을 담지 않는다.
 */
public final class WorkDaysJsonDeserializer extends ValueDeserializer<List<String>> {

    @Override
    public List<String> deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw MismatchedInputException.from(p, List.class, "workDays must be a JSON array");
        }
        List<String> codes = new ArrayList<>();
        for (JsonToken t = p.nextToken(); t != JsonToken.END_ARRAY; t = p.nextToken()) {
            if (t != JsonToken.VALUE_STRING) {
                throw MismatchedInputException.from(p, List.class, "workDays items must be JSON strings");
            }
            codes.add(p.getString());
        }
        return codes;
    }
}
