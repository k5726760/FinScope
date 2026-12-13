package com.soloproject.backend.maintenance;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.InputErrorMessages;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 관리자 점검 안내 목록 커서 (id 내림차순, 공지 관리자 커서와 같은 형식 base64url {@code {"k":[id]}}). 잘못된 값은 400 cursor */
final class MaintenanceWindowCursor {

    private MaintenanceWindowCursor() {
    }

    static String encode(JsonMapper json, long id) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.writeValueAsString(Map.of("k", List.of(id))).getBytes(StandardCharsets.UTF_8));
    }

    /** 비어 있으면 null(첫 페이지) */
    static Long decode(JsonMapper json, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            JsonNode k = json.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)).get("k");
            if (k == null || !k.isArray() || k.size() != 1 || !k.get(0).isIntegralNumber() || !k.get(0).canConvertToLong()
                    || k.get(0).asLong() < 1) {
                throw new IllegalArgumentException("bad cursor");
            }
            return k.get(0).asLong();
        } catch (RuntimeException e) {
            throw ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT, InputErrorMessages.cursor()));
        }
    }
}
