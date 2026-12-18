package com.soloproject.backend.spending;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 이상 지출 목록 커서 (API §1.6). 거래 목록과 같은 형식: 마지막 항목의 정렬 키 JSON {@code {"k":["2019-09-22",797]}}을 base64url로
 * 인코딩한 불투명 값. 커서에는 기간이 없으며 다음 페이지는 같은 {@code period}로 보낸다.
 */
final class SpendingCursor {

    record Key(LocalDate transactedOn, long id) {
    }

    private SpendingCursor() {
    }

    static String encode(JsonMapper mapper, LocalDate transactedOn, long id) {
        String json = mapper.writeValueAsString(Map.of("k", List.of(transactedOn.toString(), id)));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** 비어 있으면 null. 형식이 틀리면 {@code 400 INVALID_REQUEST}(field = cursor) */
    static Key decode(JsonMapper mapper, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            JsonNode k = mapper.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)).get("k");
            if (k == null || !k.isArray() || k.size() != 2 || !k.get(1).isIntegralNumber()) {
                throw new IllegalArgumentException("bad cursor");
            }
            return new Key(LocalDate.parse(k.get(0).asString()), k.get(1).asLong());
        } catch (RuntimeException e) {
            throw ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT,
                    InputErrorMessages.cursor()));
        }
    }
}
