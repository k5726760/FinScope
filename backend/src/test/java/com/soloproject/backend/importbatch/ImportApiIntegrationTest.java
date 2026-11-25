package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;

/** 업로드 접수·조회 API (API §4.1~4.3, AGENTS §9.2). 테스트 전용 DB, 가짜 fixture */
class ImportApiIntegrationTest extends ImportTestSupport {

    private static final byte[] FILE = kaggle("1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card",
            "1/2/2018,Paycheck,2000,credit,Paycheck,Checking");

    @Autowired
    private ImportProperties properties;

    private long storedFileCount() throws Exception {
        Path dir = Path.of(properties.storageDir());
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.count();
        }
    }

    private long dbFilePathCount() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class);
    }

    @Test
    void acceptsWith202LocationAndStoresPendingImport() {
        String token = login("a@example.com");
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "personal_transactions.csv", FILE, "1345");
        assertThat(r.status()).isEqualTo(202);
        long id = r.json().get("importId").asLong();
        assertThat(r.header("Location")).isEqualTo("/api/v1/me/imports/" + id);
        assertThat(r.json().get("status").asString()).isEqualTo("PENDING");
        assertThat(r.json().get("duplicateOf").isNull()).isTrue();

        JsonNode v = view(token, id);
        assertThat(v.get("status").asString()).isEqualTo("PENDING");
        assertThat(v.get("exchangeRate").asString()).isEqualTo("1345");
        assertThat(v.get("originalFilename").asString()).isEqualTo("personal_transactions.csv");
        assertThat(v.get("failedRows").isEmpty()).isTrue();
        assertThat(v.get("warnings").isEmpty()).isTrue();
        assertThat(v.get("warningCount").asInt()).isZero();
        assertThat(v.get("createdAt").asString()).endsWith("+09:00");
        // 접수만 했고 원장·버전·이벤트는 그대로 (적재는 워커)
        long userId = userId("a@example.com");
        assertThat(txCount(userId)).isZero();
        assertThat(ledgerVersion(userId)).isZero();
        assertThat(outboxCount(userId)).isZero();
    }

    @Test
    void sameKeySameFileReturnsStoredResponseAndDeletesExtraFile() throws Exception {
        String token = login("a@example.com");
        String key = UUID.randomUUID().toString();
        Res first = uploadKaggle(token, key, "a.csv", FILE, "1345");
        long filesAfterFirst = storedFileCount();
        Res again = uploadKaggle(token, key, "a.csv", FILE, "1345.00");   // 끝자리 0만 다른 환율 = 같은 요청
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.json()).isEqualTo(first.json());   // JSONB 저장이라 키 순서·공백은 다를 수 있다 (P2와 같음)
        assertThat(dbFilePathCount()).isEqualTo(1);
        assertThat(storedFileCount()).isEqualTo(filesAfterFirst);          // 재전송 때 저장한 파일은 지워짐
    }

    @Test
    void sameKeyDifferentRequestIs409() {
        String token = login("a@example.com");
        String key = UUID.randomUUID().toString();
        assertThat(uploadKaggle(token, key, "a.csv", FILE, "1345").status()).isEqualTo(202);
        Res r = uploadKaggle(token, key, "a.csv", FILE, "1300");
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void validationErrors() throws Exception {
        String token = login("a@example.com");
        long before = storedFileCount();
        assertThat(uploadKaggle(token, null, "a.csv", FILE, "1345").json().get("code").asString())
                .isEqualTo("INVALID_REQUEST");                                        // 키 누락
        Res noRate = uploadKaggle(token, UUID.randomUUID().toString(), "a.csv", FILE, null);
        assertThat(noRate.status()).isEqualTo(400);
        assertThat(noRate.json().get("errors").get(0).get("field").asString()).isEqualTo("exchangeRate");
        for (String bad : new String[] {"0", "-1", "abc", "123456789", "1.23456", "1e3"}) {
            assertThat(uploadKaggle(token, UUID.randomUUID().toString(), "a.csv", FILE, bad).status())
                    .as(bad).isEqualTo(400);
        }
        assertThat(upload(token, UUID.randomUUID().toString(), "a.csv", card("2026-11-01,카드,가게,1000,주유소,N"),
                "DOMESTIC_CARD", "1345").status()).isEqualTo(400);                 // 원화 파일에 환율
        assertThat(upload(token, UUID.randomUUID().toString(), "a.csv", FILE, "BANK", null).status()).isEqualTo(400);
        assertThat(upload(token, UUID.randomUUID().toString(), "a.csv", null, "KAGGLE_SAMPLE", "1345").status())
                .isEqualTo(400);                                                     // file 누락

        for (Object[] c : new Object[][] {
                {"a.txt", FILE}, {"a.csv", new byte[0]}, {"a.csv", "Date,Desc\n1,2\n".getBytes()},
                {"a.csv", (KAGGLE_HEADER + "1/1/2018,\"open,1,debit,Shopping,X\n").getBytes()}}) {
            Res r = uploadKaggle(token, UUID.randomUUID().toString(), (String) c[0], (byte[]) c[1], "1345");
            assertThat(r.status()).as((String) c[0]).isEqualTo(400);
            assertThat(r.json().get("code").asString()).isEqualTo("INVALID_FILE_FORMAT");
        }
        assertThat(storedFileCount()).isEqualTo(before);       // 검증 실패는 파일을 남기지 않는다
        assertThat(dbFilePathCount()).isZero();
    }

    @Test
    void fileLargerThan10MbIs413() throws Exception {
        String token = login("a@example.com");
        byte[] big = new byte[(int) ImportUploadService.MAX_FILE_BYTES + 1];
        System.arraycopy(FILE, 0, big, 0, FILE.length);
        java.util.Arrays.fill(big, FILE.length, big.length, (byte) '\n');
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "big.csv", big, "1345");
        assertThat(r.status()).isEqualTo(413);
        assertThat(r.json().get("code").asString()).isEqualTo("FILE_TOO_LARGE");
        assertThat(dbFilePathCount()).isZero();
    }

    @Test
    void secondUploadWhilePendingIs409AndLeavesNoFile() throws Exception {
        String token = login("a@example.com");
        assertThat(uploadKaggle(token, UUID.randomUUID().toString(), "a.csv", FILE, "1345").status()).isEqualTo(202);
        long files = storedFileCount();
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "b.csv",
                kaggle("1/5/2018,Other,1,debit,Shopping,X"), "1345");
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("IMPORT_IN_PROGRESS");
        assertThat(storedFileCount()).isEqualTo(files);
    }

    @Test
    void completedSameFileReturns200DuplicateOfEvenWithOtherFileName() throws Exception {
        String token = login("a@example.com");
        JsonNode done = processKaggle(token, FILE);
        long id = done.get("importId").asLong();
        assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
        long files = storedFileCount();
        Res r = uploadKaggle(token, UUID.randomUUID().toString(), "renamed.csv", FILE, "1345");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("importId").asLong()).isEqualTo(id);
        assertThat(r.json().get("duplicateOf").asLong()).isEqualTo(id);
        assertThat(r.json().get("status").asString()).isEqualTo("COMPLETED");
        assertThat(storedFileCount()).isEqualTo(files);
        assertThat(dbFilePathCount()).isEqualTo(1);
    }

    @Test
    void duplicateFileCheckAndFingerprintsArePerUser() {
        String a = login("a@example.com");
        String b = login("b@example.com");
        assertThat(processKaggle(a, FILE).get("insertedCount").asInt()).isEqualTo(2);
        JsonNode other = processKaggle(b, FILE);   // 같은 파일이라도 다른 사용자는 새로 접수·저장
        assertThat(other.get("insertedCount").asInt()).isEqualTo(2);
        assertThat(txCount(userId("b@example.com"))).isEqualTo(2);
    }

    @Test
    void otherUsersImportIs404AndNoTokenIs401() {
        String a = login("a@example.com");
        String b = login("b@example.com");
        long id = uploadKaggle(a, UUID.randomUUID().toString(), "a.csv", FILE, "1345").json().get("importId").asLong();
        Res r = get("/api/v1/me/imports/" + id, "Authorization", bearer(b));
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.json().get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(get("/api/v1/me/imports/999999", "Authorization", bearer(a)).status()).isEqualTo(404);
        assertThat(get("/api/v1/me/imports/" + id).status()).isEqualTo(401);
        assertThat(postMultipart("/api/v1/me/imports", "a.csv", FILE, java.util.Map.of("sourceType", "KAGGLE_SAMPLE"))
                .status()).isEqualTo(401);
    }

    @Test
    void historyUsesCursorNewestFirst() {
        String token = login("a@example.com");
        long[] ids = new long[3];
        for (int i = 0; i < 3; i++) {
            clock.advance(java.time.Duration.ofMinutes(1));
            ids[i] = processKaggle(token, kaggle("1/" + (i + 1) + "/2018,Item" + i + ",1,debit,Shopping,X"))
                    .get("importId").asLong();
        }
        Res page1 = get("/api/v1/me/imports?limit=2", "Authorization", bearer(token));
        assertThat(page1.status()).isEqualTo(200);
        assertThat(page1.json().get("items")).extracting(n -> n.get("importId").asLong()).containsExactly(ids[2], ids[1]);
        assertThat(page1.json().get("items").get(0).has("failedRows")).isFalse();
        assertThat(page1.json().get("hasNext").asBoolean()).isTrue();
        Res page2 = get("/api/v1/me/imports?limit=2&cursor=" + page1.json().get("nextCursor").asString(),
                "Authorization", bearer(token));
        assertThat(page2.json().get("items")).extracting(n -> n.get("importId").asLong()).containsExactly(ids[0]);
        assertThat(page2.json().get("hasNext").asBoolean()).isFalse();
        assertThat(get("/api/v1/me/imports?cursor=xyz", "Authorization", bearer(token)).status()).isEqualTo(400);
        assertThat(get("/api/v1/me/imports?limit=0", "Authorization", bearer(token)).status()).isEqualTo(400);
        // 다른 사용자의 이력은 보이지 않는다
        String other = login("b@example.com");
        assertThat(get("/api/v1/me/imports", "Authorization", bearer(other)).json().get("items").isEmpty()).isTrue();
    }

    @Test
    void csvTransactionsStayReadOnlyAndListedAsNotEditable() {
        String token = login("a@example.com");
        processKaggle(token, FILE);
        JsonNode item = get("/api/v1/me/transactions", "Authorization", bearer(token)).json().get("items").get(0);
        assertThat(item.get("source").asString()).isEqualTo("CSV");
        assertThat(item.get("editable").asBoolean()).isFalse();
        long id = item.get("id").asLong();
        Res patch = patchJson("/api/v1/me/transactions/" + id, json("amount", 1), "Authorization", bearer(token),
                "If-Match", "\"" + item.get("version").asLong() + "\"");
        assertThat(patch.status()).isEqualTo(409);
        assertThat(patch.json().get("code").asString()).isEqualTo("TRANSACTION_NOT_EDITABLE");
        Res del = delete("/api/v1/me/transactions/" + id, "Authorization", bearer(token));
        assertThat(del.status()).isEqualTo(409);
        assertThat(del.json().get("code").asString()).isEqualTo("TRANSACTION_NOT_EDITABLE");
    }
}
