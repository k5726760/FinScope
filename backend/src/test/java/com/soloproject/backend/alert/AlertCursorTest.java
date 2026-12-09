package com.soloproject.backend.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/** P6-5 알림 커서: 업로드 이력 커서와 같은 형식, 마이크로초 보존, 잘못된 커서 400 (API §1.6·§6) */
class AlertCursorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String b64(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void roundTripKeepsMicroseconds() {
        for (String t : new String[] {"2026-11-24T06:31:05.123456Z", "2026-11-24T06:31:05.000001Z",
                "2026-11-24T06:31:05Z", "2026-11-24T06:31:05.120Z"}) {
            Instant at = Instant.parse(t);
            String c = AlertCursor.encode(JSON, at, 42);
            assertThat(c).doesNotContain("=", "+", "/");
            assertThat(AlertCursor.decode(JSON, c)).isEqualTo(new AlertCursor.Key(at, 42));
        }
    }

    @Test
    void formatIsTheSameAsTheImportCursor() {
        String c = AlertCursor.encode(JSON, Instant.parse("2026-11-24T06:31:05.123456Z"), 7);
        String decoded = new String(Base64.getUrlDecoder().decode(c), StandardCharsets.UTF_8);
        assertThat(decoded).isEqualTo("{\"k\":[\"2026-11-24T06:31:05.123456Z\",7]}");
        assertThat(AlertCursor.decode(JSON, b64("{\"k\":[\"2026-11-24T06:31:05.123456Z\",7]}")))
                .isEqualTo(new AlertCursor.Key(Instant.parse("2026-11-24T06:31:05.123456Z"), 7));
    }

    @Test
    void blankCursorMeansFirstPage() {
        assertThat(AlertCursor.decode(JSON, null)).isNull();
        assertThat(AlertCursor.decode(JSON, "")).isNull();
        assertThat(AlertCursor.decode(JSON, "  ")).isNull();
    }

    @Test
    void malformedCursorsAreInvalidRequest() {
        String[] bad = {
            "%%%", "not-base64!", b64("not json"), b64("[1,2]"), b64("{}"), b64("{\"k\":null}"),
            b64("{\"k\":[\"2026-11-24T06:31:05Z\"]}"), b64("{\"k\":[\"2026-11-24T06:31:05Z\",1,2]}"),
            b64("{\"k\":[\"2026-11-24T06:31:05Z\",\"7\"]}"), b64("{\"k\":[\"2026-11-24T06:31:05Z\",7.5]}"),
            b64("{\"k\":[\"2026-11-24T06:31:05Z\",0]}"), b64("{\"k\":[\"2026-11-24T06:31:05Z\",-1]}"),
            b64("{\"k\":[\"2026-11-24T06:31:05Z\",99999999999999999999]}"),
            b64("{\"k\":[\"2026-13-24T06:31:05Z\",7]}"), b64("{\"k\":[\"2019-09-22\",7]}"),
            b64("{\"k\":[12345,7]}"), b64("{\"k\":[\"2026-11-24T06:31:05.123456789Z\",7]}")};
        for (String c : bad) {
            assertThatThrownBy(() -> AlertCursor.decode(JSON, c)).as(c)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
                        assertThat(e.errors()).singleElement().satisfies(d -> assertThat(d.field()).isEqualTo("cursor"));
                    });
        }
    }
}
