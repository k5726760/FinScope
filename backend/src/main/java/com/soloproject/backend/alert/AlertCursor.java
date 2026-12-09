package com.soloproject.backend.alert;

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
 * 알림 목록 커서 (API §1.6·§6). 업로드 이력 커서({@code ImportQueryService})와 같은 형식이다:
 * {@code base64url(JSON {"k": ["<created_at UTC Instant 문자열>", <id>]})}, 패딩 없음.
 * <ul>
 *   <li>{@code created_at}은 DB 정밀도(마이크로초)를 그대로 담는다. 응답의 KST 초 단위 {@code createdAt}으로 만들지 않는다.</li>
 *   <li>필터({@code unreadOnly})는 커서에 넣지 않는다(기존 계약). 필터를 바꾸면 클라이언트가 첫 페이지부터 다시 조회한다.</li>
 *   <li>커서는 정렬 키일 뿐 소유권 정보가 아니다. 다른 사용자의 커서를 보내도 조회는 항상 인증 사용자 조건으로 한다.</li>
 * </ul>
 * {@code ImportQueryService}의 커서 메서드는 private이라 공통 클래스를 바꾸지 않고 같은 형식을 여기에 둔다(P6-5 승인 범위).
 */
final class AlertCursor {

    record Key(Instant createdAt, long id) {
    }

    private AlertCursor() {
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
