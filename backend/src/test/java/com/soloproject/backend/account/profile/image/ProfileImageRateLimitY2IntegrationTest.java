package com.soloproject.backend.account.profile.image;

import static com.soloproject.backend.support.ProfileImageFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.ratelimit.RateLimitPolicy;
import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

/**
 * 통합 테스트 (PY Y2, SPEC §11.3·§10.3, 설계 §5.6): 사진 등록 요청 제한 사용자 1시간 10회. 성공·400·409·413(Content-Length 사전 거부 포함)
 * 모두 시도로 세고, 11번째는 본문을 해석하기 전에 {@code 429 TOO_MANY_REQUESTS} + {@code Retry-After}이며 아무것도 바뀌지 않는다.
 * 조회·삭제는 세지 않고 제한 중에도 동작한다. 다른 사용자는 따로 센다. 창 경계는 단위 테스트({@code ProfileImageUploadPrecheckFilterY2UnitTest})가 본다.
 */
class ProfileImageRateLimitY2IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/profile-image";
    private static final String PASSWORD = "Passw0rd!limit";

    @org.springframework.beans.factory.annotation.Autowired private ProfileImageStorage storage;

    @org.junit.jupiter.api.BeforeEach
    void clearPhotoFolder() {
        ProfileImageTestFiles.clear(storage);
    }

    private int count(long userId) {
        return RateLimiterTestAccess.currentCount(rateLimiter, RateLimitPolicy.PROFILE_IMAGE_UPLOAD_USER, Long.toString(userId));
    }

    private long id(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    @Test
    void tenAttemptsOfAnyOutcomeThen429BeforeParsingWhileGetAndDeleteStillWork() {
        String jwt = signupVerifiedAndLogin("y2-limit@example.com", PASSWORD);
        long userId = id("y2-limit@example.com");
        RateLimiterTestAccess.reset(rateLimiter);
        String[] auth = {"Authorization", bearer(jwt)};
        byte[] ok = png(100, 100, Color.RED);

        int[] expected = {200, 400, 409, 413, 400, 200, 400, 413, 200, 400};
        String etag = "\"0\"";
        for (int i = 0; i < 10; i++) {
            Res r = switch (expected[i]) {
                case 200 -> putMultipartFile(PATH, "a.png", "image/png", ok, false, "Authorization", bearer(jwt), "If-Match", etag);
                case 409 -> putMultipartFile(PATH, "a.png", "image/png", ok, false, "Authorization", bearer(jwt), "If-Match", "\"99\"");
                case 413 -> putRaw(PATH, "multipart/form-data; boundary=q", new byte[(int) ProfileImageUploadPrecheckFilter.MAX_CONTENT_LENGTH + 10],
                        false, "Authorization", bearer(jwt), "If-Match", etag);
                default -> putMultipartFile(PATH, "a.gif", "image/gif", GIF, false, "Authorization", bearer(jwt), "If-Match", etag);
            };
            assertThat(r.status()).as("attempt %d %s", i + 1, r.body()).isEqualTo(expected[i]);
            if (r.status() == 200) {
                etag = r.header("ETag");
            }
            assertThat(count(userId)).isEqualTo(i + 1);
        }
        long version = jdbcTemplate.queryForObject("SELECT profile_version FROM users WHERE id = ?", Long.class, userId);
        String key = jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, userId);

        Res limited = putMultipartFile(PATH, "a.png", "image/png", ok, false, "Authorization", bearer(jwt), "If-Match", etag,
                "X-Request-Id", "y2-429");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().get("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(limited.json().get("traceId").asString()).isEqualTo("y2-429");
        long retryAfter = Long.parseLong(limited.header("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 3600L);
        // 제한 중에는 큰 본문도 413이 아니라 429(요청 제한이 먼저), 본문을 해석하지 않으므로 형식 오류도 429
        assertThat(putRaw(PATH, "multipart/form-data; boundary=q", new byte[(int) ProfileImageUploadPrecheckFilter.MAX_CONTENT_LENGTH + 10],
                false, "Authorization", bearer(jwt), "If-Match", etag).status()).isEqualTo(429);
        assertThat(putRaw(PATH, "multipart/form-data; boundary=q", "garbage".getBytes(java.nio.charset.StandardCharsets.UTF_8), false,
                "Authorization", bearer(jwt)).status()).isEqualTo(429);
        assertThat(jdbcTemplate.queryForObject("SELECT profile_version FROM users WHERE id = ?", Long.class, userId)).isEqualTo(version);
        assertThat(jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, userId)).isEqualTo(key);

        // 조회·삭제는 세지 않고 제한 중에도 동작한다
        int counted = count(userId);
        assertThat(getBytes(PATH, auth).status()).isEqualTo(200);
        assertThat(delete(PATH, "Authorization", bearer(jwt), "If-Match", etag).status()).isEqualTo(200);
        assertThat(count(userId)).isEqualTo(counted);

        // 다른 사용자는 따로 센다
        String other = signupVerifiedAndLogin("y2-limit-other@example.com", PASSWORD);
        assertThat(putMultipartFile(PATH, "a.png", "image/png", ok, false, "Authorization", bearer(other), "If-Match", "\"0\"").status())
                .isEqualTo(200);
    }

    @Test
    void unauthenticatedRequestsAreNotCounted() {
        String jwt = signupVerifiedAndLogin("y2-limit-anon@example.com", PASSWORD);
        long userId = id("y2-limit-anon@example.com");
        RateLimiterTestAccess.reset(rateLimiter);
        for (int i = 0; i < 12; i++) {
            assertThat(putMultipartFile(PATH, "a.png", "image/png", png(64, 64, Color.RED), false).status()).isEqualTo(401);
            assertThat(putMultipartFile(PATH, "a.png", "image/png", png(64, 64, Color.RED), false, "Authorization", "Bearer bad").status())
                    .isEqualTo(401);
        }
        assertThat(count(userId)).isZero();
        assertThat(RateLimiterTestAccess.trackedKeyCount(rateLimiter)).isZero();
        assertThat(putMultipartFile(PATH, "a.png", "image/png", png(64, 64, Color.RED), false, "Authorization", bearer(jwt),
                "If-Match", "\"0\"").status()).isEqualTo(200);
    }
}
