package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;

import tools.jackson.databind.json.JsonMapper;

/** 단위 테스트 (PX X8, API §9.4): 공지 커서 왕복과 잘못된·변조된 커서의 400(field = cursor) */
class NoticeCursorUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void roundTrips() {
        Instant t = Instant.parse("2026-12-11T01:02:03.123456Z");
        assertThat(NoticeCursor.decodePublic(JSON, NoticeCursor.encodePublic(JSON, t, 42))).isEqualTo(new NoticeCursor.PublicKey(t, 42));
        assertThat(NoticeCursor.decodeAdmin(JSON, NoticeCursor.encodeAdmin(JSON, 7))).isEqualTo(7L);
        assertThat(NoticeCursor.decodePublic(JSON, null)).isNull();
        assertThat(NoticeCursor.decodePublic(JSON, " ")).isNull();
        assertThat(NoticeCursor.decodeAdmin(JSON, "")).isNull();
    }

    @Test
    void invalidCursorsAre400OnTheCursorField() {
        String[] badPublic = {"%%%", b64("x"), b64("{}"), b64("{\"k\":[]}"), b64("{\"k\":[1,2]}"),
                b64("{\"k\":[\"2026-12-11T00:00:00Z\",0]}"), b64("{\"k\":[\"2026-12-11T00:00:00Z\",-1]}"),
                b64("{\"k\":[\"2026-12-11T00:00:00.0000001Z\",1]}"), b64("{\"k\":[\"not-a-time\",1]}"),
                b64("{\"k\":[\"2026-12-11T00:00:00Z\",1.5]}"), b64("{\"k\":[\"2026-12-11T00:00:00Z\",1,2]}"),
                NoticeCursor.encodeAdmin(JSON, 3)};
        for (String c : badPublic) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> NoticeCursor.decodePublic(JSON, c));
            assertThat(e).as(c).isNotNull();
            assertThat(e.errors().getFirst().field()).isEqualTo("cursor");
        }
        String[] badAdmin = {"%%%", b64("{\"k\":[0]}"), b64("{\"k\":[\"1\"]}"), b64("{\"k\":[1,2]}"),
                NoticeCursor.encodePublic(JSON, Instant.parse("2026-12-11T00:00:00Z"), 1)};
        for (String c : badAdmin) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> NoticeCursor.decodeAdmin(JSON, c));
            assertThat(e).as(c).isNotNull();
            assertThat(e.errors().getFirst().field()).isEqualTo("cursor");
        }
    }
}
