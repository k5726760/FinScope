package com.soloproject.backend.notice;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
 * 공지 커서 (API §9.4, PX X8). 알림·감사 커서와 같은 형식 {@code base64url(JSON {"k": [...]})}, 패딩 없음.
 * <ul>
 *   <li>공개 목록: {@code ["<sort_at UTC Instant>", id]} — (sort_at, id) 내림차순 keyset. 시각은 DB 정밀도(마이크로초).</li>
 *   <li>관리자 목록: {@code [id]} — id 내림차순 (D6).</li>
 * </ul>
 * 형식이 틀리거나 변조되면 {@code 400 INVALID_REQUEST}(field = cursor). 스냅샷 일관성은 없다(SPEC §10.6).
 */
final class NoticeCursor {

    record PublicKey(Instant sortAt, long id) {
    }

    private NoticeCursor() {
    }

    static String encodePublic(JsonMapper json, Instant sortAt, long id) {
        return encode(json, Map.of("k", List.of(sortAt.toString(), id)));
    }

    static String encodeAdmin(JsonMapper json, long id) {
        return encode(json, Map.of("k", List.of(id)));
    }

    private static String encode(JsonMapper json, Map<String, ?> value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsString(value).getBytes(StandardCharsets.UTF_8));
    }

    /** 비어 있으면 null(첫 페이지) */
    static PublicKey decodePublic(JsonMapper json, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            JsonNode k = key(json, cursor);
            if (k.size() != 2 || !k.get(0).isString() || !positiveLong(k.get(1))) {
                throw new IllegalArgumentException("bad cursor");
            }
            Instant sortAt = Instant.parse(k.get(0).asString());
            if (sortAt.getNano() % 1_000 != 0) {   // DB(timestamptz)는 마이크로초까지만 있다
                throw new IllegalArgumentException("bad cursor");
            }
            return new PublicKey(sortAt, k.get(1).asLong());
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    /** 비어 있으면 null(첫 페이지) */
    static Long decodeAdmin(JsonMapper json, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            JsonNode k = key(json, cursor);
            if (k.size() != 1 || !positiveLong(k.get(0))) {
                throw new IllegalArgumentException("bad cursor");
            }
            return k.get(0).asLong();
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static JsonNode key(JsonMapper json, String cursor) {
        JsonNode k = json.readTree(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)).get("k");
        if (k == null || !k.isArray()) {
            throw new IllegalArgumentException("bad cursor");
        }
        return k;
    }

    private static boolean positiveLong(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 1;
    }

    private static ApiException invalid() {
        return ApiException.invalid(FieldErrorDetail.of("cursor", "invalid cursor", InputErrorKind.FORMAT, InputErrorMessages.cursor()));
    }
}
