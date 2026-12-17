package com.soloproject.backend.account.profile.image;

import static com.soloproject.backend.support.ProfileImageFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.io.IOException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * PY Y4 사진 오류 문구 최종 확정 (2026-12-17 사용자 승인) — 실제 HTTP·테스트 전용 DB·테스트 전용 사진 폴더, 합성 이미지만 쓴다.
 * 형식·해상도 400은 최상위 message와 errors[0].message가 같은 확정 문장이고, 용량 413은 컨트롤러 크기 검사와 Content-Length 사전 거부
 * 두 경로 모두 같은 확정 문장이다. 기대값은 운영 상수를 참조하지 않고 직접 적는다. 상태·code·field·reason과 저장 없음은 기존과 같다.
 */
class ProfileImageMessageY4IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/profile-image";
    private static final String PASSWORD = "Passw0rd!photo4";
    private static final String FORMAT = "JPG, JPEG 또는 PNG 형식의 이미지 파일을 선택해 주세요.";
    private static final String DIMENSIONS = "지원하지 않는 이미지 크기입니다. 다른 이미지를 선택해 주세요.";
    private static final String TOO_LARGE = "2MB 이하의 이미지 파일을 선택해 주세요.";

    @Autowired private ProfileImageStorage storage;

    @BeforeEach
    void reset() {
        RateLimiterTestAccess.reset(rateLimiter);
        ProfileImageTestFiles.clear(storage);
    }

    private Res put(String jwt, byte[] file) {
        return putMultipartFile(PATH, "me.png", "image/png", file, false, "Authorization", bearer(jwt), "If-Match", "\"0\"");
    }

    private static void fieldError(Res r, String reason, String message) {
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        JsonNode body = r.json();
        assertThat(body.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.get("errors")).hasSize(1);
        assertThat(body.get("errors").get(0).get("field").asString()).isEqualTo("file");
        assertThat(body.get("errors").get(0).get("reason").asString()).isEqualTo(reason);
        assertThat(body.get("errors").get(0).get("message").asString()).isEqualTo(message);
    }

    private static void tooLarge(Res r) {
        assertThat(r.status()).as(r.body()).isEqualTo(413);
        assertThat(r.json().get("code").asString()).isEqualTo("FILE_TOO_LARGE");
        assertThat(r.json().get("message").asString()).isEqualTo(TOO_LARGE);
    }

    @Test
    void formatDimensionAndSizeErrorsUseTheConfirmedPhotoMessagesAndStoreNothing() throws IOException {
        String email = "y4-photo-msg@example.com";
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        RateLimiterTestAccess.reset(rateLimiter);
        long id = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);

        fieldError(putMultipartFile(PATH, "photo.jpg", "image/jpeg", GIF, false, "Authorization", bearer(jwt), "If-Match", "\"0\""),
                "must be a JPEG or PNG image", FORMAT);
        fieldError(put(jwt, png(63, 63, Color.RED)), "must be between 64x64 and 4096x4096 pixels", DIMENSIONS);
        fieldError(put(jwt, png(4097, 64, Color.RED)), "must be between 64x64 and 4096x4096 pixels", DIMENSIONS);

        // 용량: 해석 뒤 크기 검사(2MB + 1바이트)와 본문을 읽기 전 Content-Length 사전 거부, 두 경로 모두 같은 사진 문구
        tooLarge(put(jwt, padPngTo(png(128, 128, Color.ORANGE), (int) ProfileImageProcessor.MAX_BYTES + 1)));
        byte[] junk = new byte[(int) ProfileImageUploadPrecheckFilter.MAX_CONTENT_LENGTH + 1];
        tooLarge(putRaw(PATH, "multipart/form-data; boundary=zz", junk, false, "Authorization", bearer(jwt), "If-Match", "\"0\""));

        assertThat(jdbcTemplate.queryForObject("SELECT profile_version FROM users WHERE id = ?", Long.class, id)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, id)).isNull();
    }
}
