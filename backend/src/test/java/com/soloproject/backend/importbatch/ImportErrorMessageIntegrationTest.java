package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

/**
 * CSV 업로드 접수 오류의 사용자 표시 message (2026-11-25 개선).
 * <p>
 * 바뀐 것은 {@code message}뿐이다. 각 경우에 HTTP 상태, {@code code}, {@code errors[].field}·{@code reason},
 * 응답 필드 구성, traceId = X-Request-Id가 개선 전과 같은지 함께 확인한다. P2 수동 등록 경로의 문구는 바뀌지 않는다.
 * 테스트 전용 DB, 가짜 fixture.
 */
class ImportErrorMessageIntegrationTest extends ImportTestSupport {

    /** 업로드·수동 등록 공통 키 재사용 문구 (2026-12-04 P6-7d 개선 F11) */
    private static final String KEY_REUSED_MESSAGE =
            "이전 요청과 내용이 달라 처리할 수 없습니다. 입력 내용을 확인한 후 다시 시도해 주세요.";

    private static final byte[] FILE = kaggle("1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card");
    private static final String GENERIC_INVALID = "입력값이 올바르지 않습니다.";

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** 공통 오류 형식 + 내부 정보 미노출 */
    private static void assertErrorShape(Res r, int status, String code, String message) {
        assertThat(r.status()).isEqualTo(status);
        JsonNode body = r.json();
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.get("traceId").asString()).isEqualTo(r.header("X-Request-Id"));
        String raw = r.body();
        for (String internal : new String[] {"Exception", "at com.", "storage", "imports/", "SELECT", "INSERT",
                "INVALID_ENCODING", "HEADER_MISMATCH", "HEADER_MISSING", "MALFORMED_CSV", "uq_import"}) {
            assertThat(raw).as(internal).doesNotContain(internal);
        }
    }

    private static void assertFieldError(Res r, String message, String field, String reason) {
        assertErrorShape(r, 400, "INVALID_REQUEST", message);
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId", "errors");
        assertThat(r.json().get("errors")).hasSize(1);
        assertThat(r.json().get("errors").get(0).get("field").asString()).isEqualTo(field);
        assertThat(r.json().get("errors").get(0).get("reason").asString()).isEqualTo(reason);
    }

    private static void assertFileFormat(Res r, String message) {
        assertErrorShape(r, 400, "INVALID_FILE_FORMAT", message);
        assertThat(r.json().propertyNames()).containsExactlyInAnyOrder("code", "message", "timestamp", "traceId");
    }

    @Test
    void invalidRequestMessagesKeepFieldAndReason() {
        String token = login("a@example.com");
        assertFieldError(uploadKaggle(token, null, "a.csv", FILE, "1345"),
                ImportErrorMessages.KEY_MISSING, "Idempotency-Key", "required header is missing");
        assertFieldError(uploadKaggle(token, "k".repeat(101), "a.csv", FILE, "1345"),
                ImportErrorMessages.KEY_INVALID, "Idempotency-Key", "must be at most 100 characters");
        assertFieldError(uploadKaggle(token, key(), "a.csv", FILE, null),
                ImportErrorMessages.RATE_REQUIRED, "exchangeRate", "required for KAGGLE_SAMPLE");
        for (String bad : new String[] {"0", "-1", "abc", "123456789", "1.23456", "1e3"}) {
            assertFieldError(uploadKaggle(token, key(), "a.csv", FILE, bad), ImportErrorMessages.RATE_INVALID,
                    "exchangeRate", "must be a positive decimal with up to 8 integer and 4 fraction digits");
        }
        assertFieldError(upload(token, key(), "a.csv", card("2026-11-01,카드,가게,1000,주유소,N"), "DOMESTIC_CARD", "1345"),
                ImportErrorMessages.RATE_NOT_ALLOWED, "exchangeRate", "must be empty for KRW files");
        assertFieldError(upload(token, key(), "a.csv", FILE, "BANK", null),
                ImportErrorMessages.SOURCE_TYPE, "sourceType", "must be KAGGLE_SAMPLE or DOMESTIC_CARD");
        assertThat(ImportErrorMessages.SOURCE_TYPE)   // F8: 사용자에게 보이는 이름
                .isEqualTo("데이터 유형은 국내 카드 거래 내역 또는 달러 거래 내역 중 하나를 선택해 주세요.");
        assertFieldError(upload(token, key(), "a.csv", null, "KAGGLE_SAMPLE", "1345"),
                ImportErrorMessages.FILE_REQUIRED, "file", "required part is missing");
        assertFieldError(uploadKaggle(token, key(), "a".repeat(252) + ".csv", FILE, "1345"),
                ImportErrorMessages.FILENAME_TOO_LONG, "file", "file name must be at most 255 characters");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isZero();
    }

    @Test
    void fileFormatMessagesFollowTheDetectedBranch() {
        String token = login("a@example.com");
        assertFileFormat(uploadKaggle(token, key(), "a.txt", FILE, "1345"), ImportErrorMessages.EXTENSION);
        assertFileFormat(uploadKaggle(token, key(), "a.txt", new byte[0], "1345"), ImportErrorMessages.EXTENSION);
        assertFileFormat(uploadKaggle(token, key(), "a.csv", new byte[0], "1345"), ImportErrorMessages.EMPTY_FILE);
        // 헤더 불일치: 카드 파일을 Kaggle로, Kaggle 파일을 카드로
        assertFileFormat(uploadKaggle(token, key(), "a.csv", card("2026-11-01,카드,가게,1000,주유소,N"), "1345"),
                ImportErrorMessages.HEADER_MISMATCH);
        assertFileFormat(uploadCard(token, key(), "a.csv", FILE), ImportErrorMessages.HEADER_MISMATCH);
        // UTF-8로도 CP949로도 읽을 수 없는 바이트, BOM 뒤가 잘못된 UTF-8
        assertFileFormat(uploadKaggle(token, key(), "a.csv", new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xFF}, "1345"),
                ImportErrorMessages.ENCODING);
        assertFileFormat(uploadKaggle(token, key(), "a.csv",
                new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xC3, (byte) 0x28}, "1345"),
                ImportErrorMessages.ENCODING);
        assertFileFormat(uploadKaggle(token, key(), "a.csv", "\r\n\r\n".getBytes(StandardCharsets.UTF_8), "1345"),
                ImportErrorMessages.HEADER_MISSING);
        assertFileFormat(uploadKaggle(token, key(), "a.csv",
                (KAGGLE_HEADER + "1/1/2018,\"open,1,debit,Shopping,X\n").getBytes(StandardCharsets.UTF_8), "1345"),
                ImportErrorMessages.MALFORMED_CSV);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isZero();
    }

    @Test
    void sizeConflictAndKeyReuseMessages() {
        String token = login("a@example.com");
        byte[] big = new byte[(int) ImportUploadService.MAX_FILE_BYTES + 1];
        System.arraycopy(FILE, 0, big, 0, FILE.length);
        java.util.Arrays.fill(big, FILE.length, big.length, (byte) '\n');
        Res tooLarge = uploadKaggle(token, key(), "big.csv", big, "1345");
        assertErrorShape(tooLarge, 413, "FILE_TOO_LARGE", "CSV 파일은 최대 10MB까지 업로드할 수 있습니다.");
        assertThat(tooLarge.json().has("errors")).isFalse();

        String k = key();
        assertThat(uploadKaggle(token, k, "a.csv", FILE, "1345").status()).isEqualTo(202);
        assertErrorShape(uploadKaggle(token, k, "a.csv", FILE, "1300"), 409, "IDEMPOTENCY_KEY_REUSED",
                KEY_REUSED_MESSAGE);   // F11: 수동 등록과 같은 공통 문구
        assertErrorShape(uploadKaggle(token, key(), "b.csv", kaggle("1/5/2018,Other,1,debit,Shopping,X"), "1345"),
                409, "IMPORT_IN_PROGRESS", "현재 다른 CSV 파일을 처리하고 있습니다. 완료 후 다시 시도해 주세요.");
    }

    /**
     * 수동 등록의 키 누락 검사·reason은 그대로이고, 키 재사용 문구는 업로드와 같은 공통 문구다
     * (2026-12-04 P6-7d 개선 F11, 이전 이름 manualTransactionErrorsAreUnchanged).
     */
    @Test
    void manualTransactionKeyErrorsShareTheCommonReuseMessage() {
        String token = login("a@example.com");
        String body = json("transactedOn", "2026-11-03", "description", "김밥천국", "amount", 8000, "txType", "EXPENSE",
                "category", "Restaurants", "accountName", "Cash");
        Res missing = postJson("/api/v1/me/transactions", body, "Authorization", bearer(token));
        assertFieldError(missing, GENERIC_INVALID, "Idempotency-Key", "required header is missing");

        assertThat(postJson("/api/v1/me/transactions", body, "Authorization", bearer(token), "Idempotency-Key", "p2-key")
                .status()).isEqualTo(201);
        String other = body.replace("8000", "9000");
        Res reused = postJson("/api/v1/me/transactions", other, "Authorization", bearer(token), "Idempotency-Key", "p2-key");
        assertErrorShape(reused, 409, "IDEMPOTENCY_KEY_REUSED", KEY_REUSED_MESSAGE);
    }
}
