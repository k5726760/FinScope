package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.soloproject.backend.ingestion.DomesticCardCsvAdapter;
import com.soloproject.backend.ingestion.IngestionNormalizer;
import com.soloproject.backend.ingestion.NormalizedImport;
import com.soloproject.backend.support.TestDatabaseGuard;

import tools.jackson.databind.JsonNode;

/** 업로드 파일 정리(D4)와 JDBC batch 건수 산출(SUCCESS_NO_INFO) 검증. 테스트 전용 DB만 쓴다. */
class ImportStorageAndBatchIntegrationTest extends ImportTestSupport {

    @Autowired
    private ImportFileCleaner cleaner;

    @Autowired
    private ImportLedgerWriter writer;

    private void age(String name, Duration age) throws Exception {
        Files.setLastModifiedTime(storage.resolve(name), FileTime.from(clock.instant().minus(age)));
    }

    private String filePath(long importId) {
        return jdbcTemplate.queryForObject("SELECT file_path FROM import_batches WHERE id = ?", String.class, importId);
    }

    @Test
    void cleanerDeletesOnlyOldOrphansAndFinishedFilesPastRetention() throws Exception {
        String token = login("s@example.com");
        String oldOrphan = storage.write(new byte[] {1});
        String newOrphan = storage.write(new byte[] {2});
        age(oldOrphan, Duration.ofDays(1));
        age(newOrphan, Duration.ofHours(23));

        JsonNode done = processCard(token, card("2026-11-01,카드A,가게,1000,주유소,N"));
        String doneFile = filePath(done.get("importId").asLong());
        jdbcTemplate.update("UPDATE import_batches SET completed_at = ? WHERE id = ?",
                java.sql.Timestamp.from(clock.instant().minus(Duration.ofDays(7))), done.get("importId").asLong());

        JsonNode recent = processCard(token, card("2026-11-02,카드A,가게,2000,주유소,N"));
        String recentFile = filePath(recent.get("importId").asLong());

        long pendingId = uploadCard(token, UUID.randomUUID().toString(), "p.csv", card("2026-11-03,카드A,가게,3000,주유소,N"))
                .json().get("importId").asLong();
        String pendingFile = filePath(pendingId);
        age(pendingFile, Duration.ofDays(30));                       // 오래됐어도 처리 대기 중이면 지우지 않는다

        ImportBatchRepository.Claimed processing = worker.claim().orElseThrow();
        assertThat(processing.id()).isEqualTo(pendingId);           // 처리 중(PROCESSING) 파일도 지우지 않는다

        assertThat(cleaner.purge()).isEqualTo(2);
        assertThat(storage.exists(oldOrphan)).isFalse();
        assertThat(storage.exists(doneFile)).isFalse();
        assertThat(storage.exists(newOrphan)).isTrue();
        assertThat(storage.exists(recentFile)).isTrue();
        assertThat(storage.exists(pendingFile)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batches", Long.class)).isEqualTo(3);
    }

    @Test
    void storageRejectsPathsOutsideItsFolder() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> storage.resolve("../escape.csv"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> storage.resolve("sub/x.csv"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * reWriteBatchedInserts=true 드라이버는 batch 결과로 SUCCESS_NO_INFO(-2)를 돌려준다.
     * 적재 건수는 이 값에 의존하지 않고 import_id로 다시 세므로 신규·중복 건수가 정확하다.
     */
    @Test
    void countsAreExactEvenWhenDriverReturnsSuccessNoInfo() throws Exception {
        String token = login("s@example.com");
        long userId = userId("s@example.com");
        processCard(token, card("2026-11-01,카드A,가게0,1000,주유소,N", "2026-11-01,카드A,가게1,1000,주유소,N"));
        long importId = jdbcTemplate.queryForObject("INSERT INTO import_batches (user_id, source_type, original_filename, "
                + "file_sha256, file_path, status) VALUES (?, 'DOMESTIC_CARD', 'x.csv', ?, 'x.csv', 'FAILED') RETURNING id",
                Long.class, userId, "c".repeat(64));

        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            rows.add("2026-11-01,카드A,가게" + i + ",1000,주유소,N");   // 가게0, 가게1은 이미 있음 → 중복 2건
        }
        NormalizedImport n = IngestionNormalizer.normalize(userId,
                new DomesticCardCsvAdapter().parse(card(rows.toArray(String[]::new))), null, LocalDate.of(2026, 11, 25));

        TestDatabaseGuard.TestDbSettings db = TEST_DB;
        String url = db.url() + (db.url().contains("?") ? "&" : "?") + "reWriteBatchedInserts=true";
        DriverManagerDataSource raw = new DriverManagerDataSource(url, db.username(), db.password());
        try (Connection c = raw.getConnection()) {
            TestDatabaseGuard.verifyConnection(c);                  // 같은 테스트 전용 DB·계정인지 다시 확인
            c.setAutoCommit(false);
            SingleConnectionDataSource single = new SingleConnectionDataSource(c, true);
            JdbcTemplate rewriting = new JdbcTemplate(single);
            int[][] result = writer.insertRows(rewriting, userId, importId, n.rows(), clock.instant(), 1000);
            assertThat(Arrays.stream(result).flatMapToInt(Arrays::stream).anyMatch(v -> v == Statement.SUCCESS_NO_INFO))
                    .as("driver reports SUCCESS_NO_INFO").isTrue();
            Integer inserted = rewriting.queryForObject("SELECT count(*)::int FROM transactions WHERE import_id = ?",
                    Integer.class, importId);
            assertThat(inserted).isEqualTo(2498);
            assertThat(n.rows().size() - inserted).isEqualTo(2);    // skipped_duplicate_count 산출식
            c.rollback();
        }
        assertThat(txCount(userId)).isEqualTo(2);
    }
}
