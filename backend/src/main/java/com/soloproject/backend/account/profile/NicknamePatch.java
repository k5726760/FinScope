package com.soloproject.backend.account.profile;

import java.util.ArrayList;
import java.util.List;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import tools.jackson.databind.JsonNode;

/**
 * {@code PATCH /api/v1/me} 본문 (PY Y1, API §10.1, 설계 §5.3). 지금 받는 필드는 {@code nickname} 하나다.
 * <ul>
 *   <li>필드 누락 → {@code 400}, {@value NicknamePolicy#REASON_MISSING} (닉네임을 바꾸지 않는 요청은 없다).</li>
 *   <li>JSON {@code null}·정리 후 빈 문자열 → 비우기(저장 값 {@code NULL}).</li>
 *   <li>그 밖의 필드 → {@code 400} 지원하지 않는 필드(엄격 DTO와 같은 사유·문구). 본문이 JSON 객체가 아니면 {@code 400}.</li>
 * </ul>
 * 누락과 {@code null}을 구분해야 해서 DTO 대신 {@link JsonNode}로 받아 직접 검사한다(거래 PATCH와 같은 방식, 새 의존성 없음).
 * 오류는 모아서 한 번에 돌려준다.
 *
 * @param value 저장할 닉네임 ({@code null} = 비우기)
 */
public record NicknamePatch(String value) {

    static final String UNSUPPORTED_REASON = "unknown or not allowed field";

    public static NicknamePatch parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw ApiException.invalid(FieldErrorDetail.of("body", "must be a JSON object", InputErrorKind.FORMAT,
                    InputErrorMessages.jsonObject()));
        }
        List<FieldErrorDetail> errors = new ArrayList<>();
        for (String name : body.propertyNames()) {
            if (!NicknamePolicy.FIELD.equals(name)) {
                errors.add(FieldErrorDetail.of(name, UNSUPPORTED_REASON, InputErrorKind.UNSUPPORTED_FIELD,
                        InputErrorMessages.unsupportedField()));
            }
        }
        String value = null;
        if (!body.has(NicknamePolicy.FIELD)) {
            errors.add(NicknamePolicy.error(NicknamePolicy.FIELD, NicknamePolicy.REASON_MISSING));
        } else {
            NicknamePolicy.Result result = NicknamePolicy.evaluate(body.get(NicknamePolicy.FIELD));
            if (result.valid()) {
                value = result.value();
            } else {
                errors.add(result.error(NicknamePolicy.FIELD));
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return new NicknamePatch(value);
    }

    @Override
    public String toString() {   // 닉네임 값을 로그에 남기지 않는다 (AGENTS §5)
        return "NicknamePatch[value=" + (value == null ? "null" : "***") + "]";
    }
}
