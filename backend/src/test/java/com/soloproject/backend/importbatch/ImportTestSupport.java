package com.soloproject.backend.importbatch;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.soloproject.backend.support.HttpApiTest;
import com.soloproject.backend.support.MutableClock;

import tools.jackson.databind.JsonNode;

/**
 * CSV 업로드·적재 통합 테스트 공통 기반. 테스트 전용 DB만 쓰고(PostgresIntegrationTest), 데이터는 전부 직접 만든 가짜 fixture다.
 * 워커는 test 프로필에서 자동 실행되지 않으므로 {@link #drain()}으로 직접 처리한다.
 */
@Import(MutableClock.Config.class)
abstract class ImportTestSupport extends HttpApiTest {

    protected static final String PASSWORD = "Passw0rd!demo";
    protected static final String KAGGLE_HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name\n";
    protected static final String CARD_HEADER = "이용일자,카드명,가맹점명,이용금액,업종,취소여부\n";
    /** KST 2026-11-25 12:00 */
    protected static final Instant NOON_KST = Instant.parse("2026-11-25T03:00:00Z");

    @Autowired
    protected MutableClock clock;

    @Autowired
    protected ImportWorker worker;

    @Autowired
    protected ImportFileStorage storage;

    @BeforeEach
    void resetClockAndTestStorage() {
        clock.set(NOON_KST);
        // 테스트 전용 저장 폴더(build/test-import-storage)만 비운다. 다른 경로면 실패시킨다.
        java.nio.file.Path dir = storage.resolve("x.csv").getParent();
        if (!dir.toString().replace('\\', '/').endsWith("build/test-import-storage")) {
            throw new IllegalStateException("not the test storage directory: " + dir);
        }
        storage.list().forEach(f -> storage.deleteQuietly(f.name()));
    }

    protected String login(String email) {
        return signupVerifiedAndLogin(email, PASSWORD);
    }

    protected long userId(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    protected long ledgerVersion(long userId) {
        return jdbcTemplate.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
    }

    protected int outboxCount(long userId) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM outbox_events WHERE user_id = ?", Integer.class,
                userId);
    }

    protected int txCount(long userId) {
        return jdbcTemplate.queryForObject("SELECT count(*)::int FROM transactions WHERE user_id = ?", Integer.class,
                userId);
    }

    protected static byte[] kaggle(String... rows) {
        return (KAGGLE_HEADER + String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    protected static byte[] card(String... rows) {
        return card(StandardCharsets.UTF_8, rows);
    }

    protected static byte[] card(Charset charset, String... rows) {
        return (CARD_HEADER + String.join("\n", rows) + "\n").getBytes(charset);
    }

    protected Res uploadKaggle(String token, String key, String fileName, byte[] file, String rate) {
        return upload(token, key, fileName, file, "KAGGLE_SAMPLE", rate);
    }

    protected Res uploadCard(String token, String key, String fileName, byte[] file) {
        return upload(token, key, fileName, file, "DOMESTIC_CARD", null);
    }

    protected Res upload(String token, String key, String fileName, byte[] file, String sourceType, String rate) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("sourceType", sourceType);
        fields.put("exchangeRate", rate);
        return key == null
                ? postMultipart("/api/v1/me/imports", fileName, file, fields, "Authorization", bearer(token))
                : postMultipart("/api/v1/me/imports", fileName, file, fields, "Authorization", bearer(token),
                "Idempotency-Key", key);
    }

    /** 업로드 후 워커로 처리하고 처리 상태를 돌려준다 */
    protected JsonNode uploadAndProcess(String token, byte[] file, String sourceType, String rate) {
        Res r = upload(token, UUID.randomUUID().toString(), "f.csv", file, sourceType, rate);
        if (r.status() != 202) {
            throw new IllegalStateException("upload failed: " + r.status() + " " + r.body());
        }
        drain();
        return view(token, r.json().get("importId").asLong());
    }

    protected JsonNode processKaggle(String token, byte[] file) {
        return uploadAndProcess(token, file, "KAGGLE_SAMPLE", "1345");
    }

    protected JsonNode processCard(String token, byte[] file) {
        return uploadAndProcess(token, file, "DOMESTIC_CARD", null);
    }

    protected JsonNode view(String token, long importId) {
        Res r = get("/api/v1/me/imports/" + importId, "Authorization", bearer(token));
        if (r.status() != 200) {
            throw new IllegalStateException("view failed: " + r.status());
        }
        return r.json();
    }

    protected int drain() {
        return worker.drain();
    }
}
