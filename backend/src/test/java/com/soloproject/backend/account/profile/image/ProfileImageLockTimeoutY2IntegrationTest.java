package com.soloproject.backend.account.profile.image;

import static com.soloproject.backend.support.ProfileImageFixtures.png;
import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.TestDatabaseGuard;

/**
 * 통합 테스트 (PY Y2, AGENTS §2 "PY 닉네임·프로필 사진 트랜잭션", SPEC §10.8): 다른 트랜잭션이 같은 사용자의 users 행을
 * {@code FOR NO KEY UPDATE}로 잡고 있으면 사진 등록·삭제는 약 5초 뒤 {@code 503 RESOURCE_BUSY}·{@code Retry-After: 5}이고 DB는 그대로,
 * 등록 때 미리 쓴 새 파일은 롤백 뒤 지워진다(이전 파일 유지). 잠금은 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님).
 */
class ProfileImageLockTimeoutY2IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/profile-image";

    @Autowired private ProfileImageStorage storage;

    private final CountDownLatch releaseHolder = new CountDownLatch(1);

    @org.junit.jupiter.api.BeforeEach
    void clearPhotoFolder() {
        ProfileImageTestFiles.clear(storage);
    }

    @AfterEach
    void releaseLock() {
        releaseHolder.countDown();
    }

    private Map<String, Object> row(long userId) {
        return jdbcTemplate.queryForMap("SELECT profile_image_key, profile_image_updated_at, profile_version, token_version, ledger_version, "
                + "analysis_version FROM users WHERE id = ?", userId);
    }

    private List<String> files() throws IOException {
        if (!Files.exists(storage.root())) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(storage.root())) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private CompletableFuture<Void> holdUserRow(long userId, CountDownLatch locked) {
        return CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                TestDatabaseGuard.verifyConnection(c);
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")) {
                    ps.setLong(1, userId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                    }
                }
                locked.countDown();
                assertThat(releaseHolder.await(60, TimeUnit.SECONDS)).isTrue();
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void assertBusy(Res busy, long elapsedMillis, String traceId) {
        assertThat(busy.status()).as(busy.body()).isEqualTo(503);
        assertThat(busy.json().get("code").asString()).isEqualTo("RESOURCE_BUSY");
        assertThat(busy.json().get("traceId").asString()).isEqualTo(traceId);
        assertThat(busy.header("Retry-After")).isEqualTo("5");
        assertThat(busy.body()).doesNotContain("55P03", "lock_timeout", "SQL", ".jpg");
        assertThat(elapsedMillis).isBetween(4_500L, 30_000L);
    }

    @Test
    void uploadAndDeleteWaitAtMostFiveSecondsThenFailWithResourceBusyChangingNothing() throws Exception {
        RateLimiterTestAccess.reset(rateLimiter);
        String jwt = signupVerifiedAndLogin("y2-busy@example.com", "Passw0rd!busy2");
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, "y2-busy@example.com");
        assertThat(putMultipartFile(PATH, "a.png", "image/png", png(100, 100, Color.RED), false, "Authorization", bearer(jwt),
                "If-Match", "\"0\"").status()).isEqualTo(200);
        Map<String, Object> before = row(userId);
        List<String> filesBefore = files();
        assertThat(filesBefore).hasSize(1);

        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdUserRow(userId, locked);
        assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        Res put = putMultipartFile(PATH, "b.png", "image/png", png(100, 100, Color.BLUE), false, "Authorization", bearer(jwt),
                "If-Match", "\"1\"", "X-Request-Id", "trace-y2-put-503");
        assertBusy(put, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), "trace-y2-put-503");
        assertThat(files()).isEqualTo(filesBefore);                         // 미리 쓴 새 파일은 지워졌다

        started = System.nanoTime();
        Res del = delete(PATH, "Authorization", bearer(jwt), "If-Match", "\"1\"", "X-Request-Id", "trace-y2-del-503");
        assertBusy(del, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), "trace-y2-del-503");
        assertThat(row(userId)).isEqualTo(before);
        assertThat(files()).isEqualTo(filesBefore);

        releaseHolder.countDown();
        holder.get(30, TimeUnit.SECONDS);
        Res ok = delete(PATH, "Authorization", bearer(jwt), "If-Match", "\"1\"");
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.header("ETag")).isEqualTo("\"2\"");
        assertThat(files()).isEmpty();
    }
}
