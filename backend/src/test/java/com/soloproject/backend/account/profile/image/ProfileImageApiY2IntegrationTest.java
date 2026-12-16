package com.soloproject.backend.account.profile.image;

import static com.soloproject.backend.support.ProfileImageFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;

import com.soloproject.backend.global.ratelimit.RateLimiterTestAccess;
import com.soloproject.backend.support.HttpApiTest;

import tools.jackson.databind.JsonNode;

/**
 * 통합 테스트 (PY Y2, SPEC §11.3, API §2.4·§10.3, AGENTS §9.7 Y2, 설계 §10.2): 실제 HTTP·테스트 전용 DB(soloproject_test)·테스트 전용 사진 폴더
 * ({@code build/test-profile-images/<무작위>})만 쓴다. 사진은 직접 만든 합성 이미지다.
 * <ul>
 *   <li>조회 204·200과 응답 헤더, 키는 있는데 파일 없음 500, {@code GET /me}의 hasProfileImage·profileImageUpdatedAt·ETag</li>
 *   <li>등록·변경·삭제(이전 파일 삭제, 버전 +1, no-op), If-Match 누락 400·불일치 409, 닉네임과 같은 버전 충돌</li>
 *   <li>입력 오류 400(파일 없음·형식·해상도·손상) 메시지, 크기 413(정확히 2MB 허용, Content-Length 사전 거부, 청크 전송)</li>
 *   <li>DB·파일 정합성: 쓰기 실패·DB 실패(롤백)·이전 파일 삭제 실패 → 고아 정리, 동시 등록 하나만 성공, 다른 사용자 불변</li>
 *   <li>불변: token_version·ledger_version·analysis_version·비밀번호·역할·이메일 인증·금융 데이터·Outbox·계정 토큰·감사 기록</li>
 * </ul>
 */
class ProfileImageApiY2IntegrationTest extends HttpApiTest {

    private static final String PATH = "/api/v1/me/profile-image";
    private static final String ME = "/api/v1/me";
    private static final String PASSWORD = "Passw0rd!photo";

    @Autowired private ProfileImageStorage storage;
    @Autowired private ProfileImageWriter writerProxy;
    @Autowired private ProfileImageOrphanCleaner cleaner;
    @Autowired private Clock clock;

    @BeforeEach
    void reset() {
        RateLimiterTestAccess.reset(rateLimiter);
        ProfileImageTestFiles.clear(storage);   // DB는 공통 초기화가 비우지만 같은 컨텍스트의 사진 폴더는 남는다
    }

    @AfterEach
    void clearSeams() {
        storage.setFaults(null);
        writer().setHook(null);
    }

    private ProfileImageWriter writer() {
        return AopTestUtils.getTargetObject(writerProxy);
    }

    private record Acct(long id, String jwt) {
    }

    private Acct verified(String email) {
        String jwt = signupVerifiedAndLogin(email, PASSWORD);
        RateLimiterTestAccess.reset(rateLimiter);
        return new Acct(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email), jwt);
    }

    private Res put(Acct a, String ifMatch, byte[] file) {
        return ifMatch == null ? putMultipartFile(PATH, "me.png", "image/png", file, false, "Authorization", bearer(a.jwt()))
                : putMultipartFile(PATH, "me.png", "image/png", file, false, "Authorization", bearer(a.jwt()), "If-Match", ifMatch);
    }

    private Res remove(Acct a, String ifMatch) {
        return ifMatch == null ? delete(PATH, "Authorization", bearer(a.jwt()))
                : delete(PATH, "Authorization", bearer(a.jwt()), "If-Match", ifMatch);
    }

    private BinaryRes image(Acct a) {
        return getBytes(PATH, "Authorization", bearer(a.jwt()));
    }

    private String key(long userId) {
        return jdbcTemplate.queryForObject("SELECT profile_image_key FROM users WHERE id = ?", String.class, userId);
    }

    private long version(long userId) {
        return jdbcTemplate.queryForObject("SELECT profile_version FROM users WHERE id = ?", Long.class, userId);
    }

    private List<String> files() throws IOException {
        Path root = storage.root();
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(root)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /** 사진 외 모든 사용자 상태·금융 데이터·이벤트 (불변 확인용) */
    private Map<String, Object> invariants(long userId) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(jdbcTemplate.queryForMap("SELECT token_version, ledger_version, analysis_version, "
                + "password_hash, role, email_verified_at, nickname, email FROM users WHERE id = ?", userId));
        m.putAll(jdbcTemplate.queryForMap("SELECT (SELECT count(*) FROM transactions) AS tx, (SELECT count(*) FROM financial_profiles) AS fp, "
                + "(SELECT count(*) FROM import_batches) AS imports, (SELECT count(*) FROM outbox_events) AS outbox, "
                + "(SELECT count(*) FROM alerts) AS alerts, (SELECT count(*) FROM monthly_pattern_snapshots) AS snapshots, "
                + "(SELECT count(*) FROM idempotency_keys) AS idem, (SELECT count(*) FROM account_tokens) AS tokens, "
                + "(SELECT count(*) FROM admin_audit_logs) AS audit"));
        return m;
    }

    private static JsonNode error(Res r, int status, String code) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.json().get("code").asString()).isEqualTo(code);
        return r.json();
    }

    private static void fieldError(Res r, String reason, String message) {
        JsonNode body = error(r, 400, "INVALID_REQUEST");
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.get("errors")).hasSize(1);
        assertThat(body.get("errors").get(0).get("field").asString()).isEqualTo("file");
        assertThat(body.get("errors").get(0).get("reason").asString()).isEqualTo(reason);
    }

    // ================================================================== 조회·등록·변경·삭제

    @Test
    void fullLifecycleWithHeadersVersionsAndPreviousFileDeletion() throws IOException {
        Acct a = verified("y2-life@example.com");
        Map<String, Object> before = invariants(a.id());
        assertThat(storage.root().toString().replace('\\', '/')).contains("/backend/build/test-profile-images/");

        // 미등록: GET /me false·null, 사진 조회 204 no-store 본문 없음
        Res me0 = get(ME, "Authorization", bearer(a.jwt()));
        assertThat(me0.json().get("hasProfileImage").asBoolean()).isFalse();
        assertThat(me0.json().get("profileImageUpdatedAt").isNull()).isTrue();
        assertThat(me0.json().has("profileImageKey")).isFalse();
        assertThat(me0.header("ETag")).isEqualTo("\"0\"");
        BinaryRes none = image(a);
        assertThat(none.status()).isEqualTo(204);
        assertThat(none.body()).isEmpty();
        assertThat(none.header("Cache-Control")).contains("no-store");

        // 등록
        Res first = put(a, "\"0\"", jpeg(800, 600, Color.BLUE));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(first.header("ETag")).isEqualTo("\"1\"");
        assertThat(first.json().get("hasProfileImage").asBoolean()).isTrue();
        OffsetDateTime at = OffsetDateTime.parse(first.json().get("profileImageUpdatedAt").asString());
        assertThat(at.getOffset().getTotalSeconds()).isEqualTo(9 * 3600);
        assertThat(at.getNano()).isZero();
        assertThat(first.json().propertyNames()).containsExactlyInAnyOrder("userId", "email", "createdAt", "role", "emailVerified",
                "nickname", "hasProfileImage", "profileImageUpdatedAt");
        assertThat(first.body()).doesNotContain(".jpg", "build", "profile-images");
        String key1 = key(a.id());
        assertThat(key1).matches(ProfileImageStorage.MANAGED_NAME);
        assertThat(files()).containsExactly(key1);
        assertThat(version(a.id())).isEqualTo(1);

        BinaryRes got = image(a);
        assertThat(got.status()).isEqualTo(200);
        assertThat(got.header("Content-Type")).isEqualTo("image/jpeg");
        assertThat(got.header("Cache-Control")).contains("no-store");
        assertThat(got.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(got.header("Content-Disposition")).isEqualTo("inline; filename=\"profile.jpg\"");
        BufferedImage stored = decode(got.body());
        assertThat(stored.getWidth()).isEqualTo(256);
        assertThat(stored.getHeight()).isEqualTo(256);
        assertThat(got.body()).isEqualTo(Files.readAllBytes(storage.root().resolve(key1)));
        assertThat(jpegMarkers(got.body())).doesNotContain(0xE1, 0xE2, 0xFE);
        Res me1 = get(ME, "Authorization", bearer(a.jwt()));
        assertThat(me1.header("ETag")).isEqualTo("\"1\"");
        assertThat(me1.json().get("hasProfileImage").asBoolean()).isTrue();

        // 변경: 새 파일, 이전 파일 삭제, 버전 +1
        Res second = put(a, "\"1\"", png(300, 300, Color.GREEN));
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.header("ETag")).isEqualTo("\"2\"");
        String key2 = key(a.id());
        assertThat(key2).isNotEqualTo(key1);
        assertThat(files()).containsExactly(key2);

        // 삭제: 파일 삭제, 버전 +1, 키·시각 NULL, 조회 204
        Res removed = remove(a, "\"2\"");
        assertThat(removed.status()).isEqualTo(200);
        assertThat(removed.header("ETag")).isEqualTo("\"3\"");
        assertThat(removed.json().get("hasProfileImage").asBoolean()).isFalse();
        assertThat(removed.json().get("profileImageUpdatedAt").isNull()).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT num_nonnulls(profile_image_key, profile_image_updated_at) FROM users WHERE id = ?",
                Integer.class, a.id())).isZero();
        assertThat(files()).isEmpty();
        assertThat(image(a).status()).isEqualTo(204);

        // 사진이 없을 때 삭제: If-Match 확인 후 no-op(버전 그대로)
        Res noop = remove(a, "\"3\"");
        assertThat(noop.status()).isEqualTo(200);
        assertThat(noop.header("ETag")).isEqualTo("\"3\"");
        assertThat(version(a.id())).isEqualTo(3);
        error(remove(a, "\"2\""), 409, "CONCURRENT_MODIFICATION");    // no-op이어도 버전 확인이 먼저
        error(remove(a, null), 400, "INVALID_REQUEST");

        assertThat(invariants(a.id())).isEqualTo(before);
        assertThat(get(ME, "Authorization", bearer(a.jwt())).status()).isEqualTo(200);   // 기존 JWT 그대로 유효(token_version 불변)
    }

    @Test
    void ifMatchIsRequiredAndCheckedAndSharesTheVersionWithNickname() throws IOException {
        Acct a = verified("y2-etag@example.com");
        byte[] ok = png(100, 100, Color.RED);
        JsonNode missing = error(put(a, null, ok), 400, "INVALID_REQUEST");
        assertThat(missing.get("errors").get(0).get("field").asString()).isEqualTo("If-Match");
        error(put(a, "abc", ok), 400, "INVALID_REQUEST");                      // 숫자가 아닌 형식(따옴표 없는 "1"은 기존 EntityTags가 허용)
        error(put(a, "\"5\"", ok), 409, "CONCURRENT_MODIFICATION");
        // API §10.3 순서: If-Match 누락·형식(400)은 파일 검사보다 먼저, 버전 비교(409)는 파일 검사 뒤 잠금 단계
        JsonNode noHeaderNoFile = error(putMultipartFile(PATH, "x.png", "image/png", null, false, "Authorization", bearer(a.jwt())),
                400, "INVALID_REQUEST");
        assertThat(noHeaderNoFile.get("errors").get(0).get("field").asString()).isEqualTo("If-Match");
        fieldError(putMultipartFile(PATH, "x.png", "image/png", null, false, "Authorization", bearer(a.jwt()), "If-Match", "\"5\""),
                ProfileImageErrors.EMPTY_REASON, ProfileImageErrors.EMPTY_MESSAGE);
        assertThat(version(a.id())).isZero();
        assertThat(files()).isEmpty();

        // 닉네임 수정이 버전을 올리면 그 전 ETag로 사진을 바꿀 수 없다(같은 profile_version)
        Res nick = patchJson(ME, "{\"nickname\":\"핀플래너\"}", "Authorization", bearer(a.jwt()), "If-Match", "\"0\"");
        assertThat(nick.header("ETag")).isEqualTo("\"1\"");
        error(put(a, "\"0\"", ok), 409, "CONCURRENT_MODIFICATION");
        assertThat(files()).isEmpty();                                            // 409면 새 파일도 남지 않는다
        Res photo = put(a, "\"1\"", ok);
        assertThat(photo.header("ETag")).isEqualTo("\"2\"");
        assertThat(photo.json().get("nickname").asString()).isEqualTo("핀플래너");
        // 반대로 사진이 버전을 올리면 그 전 ETag로 닉네임을 바꿀 수 없다
        error(patchJson(ME, "{\"nickname\":\"다른이름\"}", "Authorization", bearer(a.jwt()), "If-Match", "\"1\""), 409,
                "CONCURRENT_MODIFICATION");
        assertThat(jdbcTemplate.queryForObject("SELECT nickname FROM users WHERE id = ?", String.class, a.id())).isEqualTo("핀플래너");
    }

    // ================================================================== 입력 오류

    @Test
    void invalidFilesAre400WithThePhotoMessagesAndNothingChanges() throws IOException {
        Acct a = verified("y2-bad@example.com");
        Map<String, Object> before = invariants(a.id());
        fieldError(putMultipartFile(PATH, "x.png", "image/png", null, false, "Authorization", bearer(a.jwt()), "If-Match", "\"0\""),
                ProfileImageErrors.EMPTY_REASON, ProfileImageErrors.EMPTY_MESSAGE);
        fieldError(put(a, "\"0\"", new byte[0]), ProfileImageErrors.EMPTY_REASON, ProfileImageErrors.EMPTY_MESSAGE);
        for (byte[] bad : new byte[][] {GIF, SVG, DISGUISED_TEXT}) {
            fieldError(putMultipartFile(PATH, "photo.jpg", "image/jpeg", bad, false, "Authorization", bearer(a.jwt()), "If-Match", "\"0\""),
                    ProfileImageErrors.FORMAT_REASON, ProfileImageErrors.FORMAT_MESSAGE);   // 확장자·Content-Type을 믿지 않는다
        }
        fieldError(put(a, "\"0\"", png(63, 63, Color.RED)), ProfileImageErrors.DIMENSIONS_REASON, ProfileImageErrors.DIMENSIONS_MESSAGE);
        fieldError(put(a, "\"0\"", png(4097, 64, Color.RED)), ProfileImageErrors.DIMENSIONS_REASON, ProfileImageErrors.DIMENSIONS_MESSAGE);
        fieldError(put(a, "\"0\"", patchJpegSize(jpeg(64, 64, Color.RED), 60_000, 60_000)), ProfileImageErrors.DIMENSIONS_REASON,
                ProfileImageErrors.DIMENSIONS_MESSAGE);   // 작은 파일이 큰 해상도를 선언: 디코딩 전 거부
        byte[] full = jpeg(200, 200, Color.RED);
        fieldError(put(a, "\"0\"", java.util.Arrays.copyOf(full, full.length / 2)), ProfileImageErrors.UNREADABLE_REASON,
                ProfileImageErrors.UNREADABLE_MESSAGE);
        // 파트 이름이 file이 아니면 파일 없음과 같다
        Res wrongPart = putRaw(PATH, "multipart/form-data; boundary=b", ("--b\r\nContent-Disposition: form-data; name=\"photo\"; "
                + "filename=\"a.png\"\r\nContent-Type: image/png\r\n\r\nxx\r\n--b--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                false, "Authorization", bearer(a.jwt()), "If-Match", "\"0\"");
        fieldError(wrongPart, ProfileImageErrors.EMPTY_REASON, ProfileImageErrors.EMPTY_MESSAGE);
        // multipart가 아니면 400·415 계열이며 저장 없음
        Res json = putJson(PATH, "{}", "Authorization", bearer(a.jwt()), "If-Match", "\"0\"");
        assertThat(json.status()).isBetween(400, 499);
        assertThat(version(a.id())).isZero();
        assertThat(key(a.id())).isNull();
        assertThat(files()).isEmpty();
        assertThat(invariants(a.id())).isEqualTo(before);
    }

    @Test
    void sizeLimitsAre413ExactTwoMegabytesIsAcceptedAndContentLengthIsRejectedBeforeTheBody() throws IOException {
        Acct a = verified("y2-size@example.com");
        byte[] exact = padPngTo(png(128, 128, Color.ORANGE), (int) ProfileImageProcessor.MAX_BYTES);
        Res ok = put(a, "\"0\"", exact);
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);

        byte[] over = padPngTo(png(128, 128, Color.ORANGE), (int) ProfileImageProcessor.MAX_BYTES + 1);
        JsonNode tooLarge = error(put(a, "\"1\"", over), 413, "FILE_TOO_LARGE");
        assertThat(tooLarge.get("message").asString()).isEqualTo(ProfileImageErrors.TOO_LARGE_MESSAGE);

        // Content-Length가 상한(2MB + 64KiB)을 넘으면 본문을 읽기 전에 413: 이미지가 아닌 본문이어도 400이 아니라 413
        byte[] junk = new byte[(int) ProfileImageUploadPrecheckFilter.MAX_CONTENT_LENGTH + 1];
        JsonNode pre = error(putRaw(PATH, "multipart/form-data; boundary=zz", junk, false, "Authorization", bearer(a.jwt()), "If-Match", "\"1\""),
                413, "FILE_TOO_LARGE");
        assertThat(pre.get("message").asString()).isEqualTo(ProfileImageErrors.TOO_LARGE_MESSAGE);

        // Content-Length 없이(청크) 보낸 2MB 초과 파일은 해석 뒤 크기 검사로 413
        JsonNode chunked = error(putMultipartFile(PATH, "big.png", "image/png", over, true, "Authorization", bearer(a.jwt()),
                "If-Match", "\"1\""), 413, "FILE_TOO_LARGE");
        assertThat(chunked.get("message").asString()).isEqualTo(ProfileImageErrors.TOO_LARGE_MESSAGE);
        // 청크로 보낸 정상 파일은 성공
        Res chunkedOk = putMultipartFile(PATH, "ok.png", "image/png", png(100, 100, Color.CYAN), true, "Authorization", bearer(a.jwt()),
                "If-Match", "\"1\"");
        assertThat(chunkedOk.status()).as(chunkedOk.body()).isEqualTo(200);
        assertThat(version(a.id())).isEqualTo(2);
        assertThat(files()).containsExactly(key(a.id()));
    }

    // ================================================================== DB·파일 정합성

    @Test
    void aWriteFailureIs500AndLeavesNoFileAndNoDatabaseChange() throws IOException {
        Acct a = verified("y2-writefail@example.com");
        assertThat(put(a, "\"0\"", png(100, 100, Color.RED)).status()).isEqualTo(200);
        String old = key(a.id());
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void afterPartialWrite(String name) throws IOException {
                throw new IOException("disk full");
            }
        });
        JsonNode body = error(put(a, "\"1\"", png(100, 100, Color.BLUE)), 500, "INTERNAL_ERROR");
        assertThat(body.toString()).doesNotContain("disk full", ".jpg", "IOException");
        assertThat(key(a.id())).isEqualTo(old);
        assertThat(version(a.id())).isEqualTo(1);
        assertThat(files()).containsExactly(old);
    }

    @Test
    void aDatabaseFailureAfterTheUpdateRollsBackAndDeletesTheNewFile() throws IOException {
        Acct a = verified("y2-dbfail@example.com");
        assertThat(put(a, "\"0\"", png(100, 100, Color.RED)).status()).isEqualTo(200);
        String old = key(a.id());
        writer().setHook(() -> {
            throw new IllegalStateException("simulated failure after update");
        });
        error(put(a, "\"1\"", png(100, 100, Color.BLUE)), 500, "INTERNAL_ERROR");
        error(remove(a, "\"1\""), 500, "INTERNAL_ERROR");
        writer().setHook(null);
        assertThat(key(a.id())).isEqualTo(old);
        assertThat(version(a.id())).isEqualTo(1);
        assertThat(files()).containsExactly(old);                      // 새 파일은 롤백 뒤 지워지고 이전 파일은 남는다
        assertThat(image(a).status()).isEqualTo(200);
    }

    @Test
    void aFailedPreviousFileDeleteKeepsTheResponseAndTheCleanerRemovesTheOrphanLater() throws IOException {
        Acct a = verified("y2-orphan@example.com");
        assertThat(put(a, "\"0\"", png(100, 100, Color.RED)).status()).isEqualTo(200);
        String old = key(a.id());
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void beforeDelete(String name) throws IOException {
                throw new IOException("locked");
            }
        });
        Res changed = put(a, "\"1\"", png(100, 100, Color.BLUE));
        assertThat(changed.status()).isEqualTo(200);                   // 커밋 뒤 삭제 실패는 응답에 영향 없음
        String current = key(a.id());
        assertThat(files()).containsExactlyInAnyOrder(old, current);
        storage.setFaults(null);

        // 유예 안이면 지우지 않는다
        assertThat(cleaner.purge(100).deleted()).isZero();
        assertThat(files()).containsExactlyInAnyOrder(old, current);
        // 유예가 지나면 참조되지 않는 이전 파일만 지운다(참조 중인 현재 파일은 오래돼도 남는다)
        FileTime longAgo = FileTime.from(clock.instant().minus(Duration.ofDays(2)));
        Files.setLastModifiedTime(storage.root().resolve(old), longAgo);
        Files.setLastModifiedTime(storage.root().resolve(current), longAgo);
        ProfileImageOrphanCleaner.Result r = cleaner.purge(100);
        assertThat(r.deleted()).isEqualTo(1);
        assertThat(files()).containsExactly(current);
        assertThat(image(a).status()).isEqualTo(200);
        assertThat(cleaner.purge(100).deleted()).isZero();             // 다시 실행해도 같은 결과
    }

    @Test
    void aReferencedButMissingFileIs500WithoutLeakingThePath() throws IOException {
        Acct a = verified("y2-missing@example.com");
        assertThat(put(a, "\"0\"", png(100, 100, Color.RED)).status()).isEqualTo(200);
        String k = key(a.id());
        Files.delete(storage.root().resolve(k));
        Res r = get(PATH, "Authorization", bearer(a.jwt()));
        JsonNode body = error(r, 500, "INTERNAL_ERROR");
        assertThat(body.toString()).doesNotContain(k, "build", "NoSuchFile");
        assertThat(get(ME, "Authorization", bearer(a.jwt())).json().get("hasProfileImage").asBoolean()).isTrue();   // DB는 그대로
        // 삭제로 복구할 수 있다(파일이 없어도 키를 지운다)
        Res removed = remove(a, "\"1\"");
        assertThat(removed.status()).isEqualTo(200);
        assertThat(image(a).status()).isEqualTo(204);
    }

    @Test
    void concurrentUploadsWithTheSameVersionLetOnlyOneWinAndLeaveOnlyItsFile() throws Exception {
        Acct a = verified("y2-race@example.com");
        int n = 4;
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Res>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Color c = new Color(40 * i, 100, 200);
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return put(a, "\"0\"", png(200, 200, c));
            }));
        }
        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<Res> f : futures) {
            statuses.add(f.get(60, TimeUnit.SECONDS).status());
        }
        assertThat(statuses).containsOnly(200, 409);
        assertThat(statuses.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(version(a.id())).isEqualTo(1);
        assertThat(files()).containsExactly(key(a.id()));               // 진 요청들의 새 파일은 롤백 뒤 지워졌다
    }

    @Test
    void eachUserOnlySeesAndChangesTheirOwnPhoto() throws IOException {
        Acct a = verified("y2-own-a@example.com");
        Acct b = verified("y2-own-b@example.com");
        assertThat(put(a, "\"0\"", png(100, 100, Color.RED)).status()).isEqualTo(200);
        Map<String, Object> aRow = jdbcTemplate.queryForMap("SELECT profile_image_key, profile_image_updated_at, profile_version FROM users "
                + "WHERE id = ?", a.id());
        assertThat(image(b).status()).isEqualTo(204);
        assertThat(remove(b, "\"0\"").status()).isEqualTo(200);
        assertThat(put(b, "\"0\"", png(100, 100, Color.GREEN)).status()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForMap("SELECT profile_image_key, profile_image_updated_at, profile_version FROM users WHERE id = ?",
                a.id())).isEqualTo(aRow);
        assertThat(image(a).body()).isNotEqualTo(image(b).body());
        // 사용자 id를 받는 사진 경로는 없다
        assertThat(get(PATH + "/" + a.id(), "Authorization", bearer(b.jwt())).status()).isEqualTo(404);
        assertThat(get("/api/v1/admin/users/" + a.id() + "/profile-image", "Authorization", bearer(b.jwt())).status()).isIn(403, 404);
        assertThat(files()).containsExactlyInAnyOrder(key(a.id()), key(b.id()));
    }

    @Test
    void noTokenIs401AndANonexistentUserIs401() {
        assertThat(get(PATH).status()).isEqualTo(401);
        assertThat(putMultipartFile(PATH, "a.png", "image/png", png(64, 64, Color.RED), false).status()).isEqualTo(401);
        assertThat(delete(PATH).status()).isEqualTo(401);
        Acct a = verified("y2-gone@example.com");
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", a.id());
        assertThat(image(a).status()).isEqualTo(401);
        assertThat(remove(a, "\"0\"").status()).isEqualTo(401);
    }
}
