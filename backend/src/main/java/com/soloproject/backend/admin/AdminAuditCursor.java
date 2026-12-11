package com.soloproject.backend.admin;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.error.InputErrorMessages;
import com.soloproject.backend.global.error.InputErrorKind;
import com.soloproject.backend.global.error.ApiException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 관리자 감사 기록 커서 (API §9.3). 알림·업로드 이력 커서와 같은 형식이다:
 * {@code base64url(JSON {"k": ["<created_at UTC Instant 문자열>", <id>]})}, 패딩 없음. 시각은 DB 정밀도(마이크로초)를 그대로 담는다.
 * 형식이 틀리면 {@code 400 INVALID_REQUEST}(field = cursor). 알림 커서는 package-private이라 같은 형식을 여기에 둔다.
 */
final class AdminAuditCursor {

    record Key(Instant createdAt, long id) {
    }

    private AdminAuditCursor() {
    }

    static String encode(JsonMapper jsonMapper, Instant createdAt, long id) {
        String json = jsonMapper.writeValueAsString(Map.of("k", List.of(createdAt.toString(), id)));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** 비어 있으면 null(첫 페이지). 형식이 틀리면 {@code 400 INVALID_REQUEST} (field = cursor) */
    static Key decode(JsonMapper jsonMapper, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            JsonNode k = jsonMapper.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8))
                    .get("k");
            if (k == null || !k.isArray() || k.size() != 2 || !k.get(0).isString() || !k.get(1).isIntegralNumber()
                    || !k.get(1).canConvertToLong() || k.get(1).asLong() < 1) {
                throw new IllegalArgumentException("bad cursor");
            }
            Instant createdAt = Instant.parse(k.get(0).asString());
            if (createdAt.getNano() % 1_000 != 0) {   // DB(timestamptz)는 마이크로초까지만 있다
                throw new IllegalArgumentException("bad cursor");
            }
            return new Key(createdAt, k.get(1).asLong());
        } catch (RuntimeException e) {
            throw ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT,
                    InputErrorMessages.cursor()));
        }
    }
}
