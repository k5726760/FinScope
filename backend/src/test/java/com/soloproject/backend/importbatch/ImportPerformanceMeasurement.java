package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.support.GuardedDatabaseReset;
import com.soloproject.backend.ingestion.DomesticCardCsvAdapter;
import com.soloproject.backend.ingestion.IngestionNormalizer;
import com.soloproject.backend.ingestion.NormalizedImport;
import com.soloproject.backend.ingestion.ParseResult;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * CSV 적재 성능 측정 (SPEC §7, D6). 일반 빌드에서는 실행하지 않고 {@code gradlew importPerformanceTest}로만 실행한다.
 * <ul>
 *   <li>데이터: 직접 만든 가짜 5만 행(가상 국내 카드 형식). 실제 개인정보·Kaggle 원본을 쓰지 않는다.</li>
 *   <li>DB: 테스트 전용 DB만 (PostgresIntegrationTest의 보호 로직 통과 후).</li>
 *   <li>같은 조건: 같은 정규화 행, 같은 INSERT ... ON CONFLICT DO NOTHING SQL, 빈 transactions 테이블, 한 트랜잭션(측정에 커밋 포함).</li>
 *   <li>모드마다 예열 1회 후 3회 측정, 중앙값 기록. 결과는 build/reports/import-performance.txt.</li>
 * </ul>
 */
class ImportPerformanceMeasurement extends PostgresIntegrationTest {

    private static final int ROWS = 50_000;
    private static final int RUNS = 3;

    @Autowired
    private ImportLedgerWriter writer;

    @Autowired
    private ImportProperties properties;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private ImportWorker worker;

    @Autowired
    private ImportFileStorage storage;

    @Autowired
    private ImportBatchRepository imports;

    @Autowired
    private Clock clock;

    private long userId;

    private byte[] fixture() {
        StringBuilder sb = new StringBuilder("이용일자,카드명,가맹점명,이용금액,업종,취소여부\n");
        String[] industries = {"일반음식점", "커피전문점", "주유소", "대형마트", "온라인쇼핑"};
        for (int i = 0; i < ROWS; i++) {
            LocalDate d = LocalDate.of(2025, 1, 1).plusDays(i % 300);
            sb.append(d).append(",테스트카드,가상가맹점").append(i % 2000).append(',').append(1000 + (i * 37) % 90000)
                    .append(',').append(industries[i % industries.length]).append(",N\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void resetLedger() {
        // 2026-12-08: 검사한 연결로 TRUNCATE (soloproject_test 한정·보존 표식·unitTest 금지)
        try {
            GuardedDatabaseReset.executeDestructive(dataSource,
                    "TRUNCATE transactions, import_batches, outbox_events RESTART IDENTITY CASCADE");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("guarded reset failed", e);
        }
    }

    private long importRow() {
        return jdbcTemplate.queryForObject("INSERT INTO import_batches (user_id, source_type, original_filename, "
                + "file_sha256, file_path, status) VALUES (?, 'DOMESTIC_CARD', 'perf.csv', repeat('f', 64), 'perf.csv', "
                + "'FAILED') RETURNING id", Long.class, userId);
    }

    private long timeInsert(NormalizedImport n, boolean batch) {
        resetLedger();
        long importId = importRow();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        long start = System.nanoTime();
        tx.executeWithoutResult(s -> {
            if (batch) {
                writer.insertRows(jdbcTemplate, userId, importId, n.rows(), clock.instant(), properties.jdbcBatchSize());
            } else {
                writer.insertRowsOneByOne(jdbcTemplate, userId, importId, n.rows(), clock.instant());
            }
        });
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(writer.countByImport(importId)).isEqualTo(ROWS);
        return ms;
    }

    private static long median(long[] v) {
        long[] c = v.clone();
        Arrays.sort(c);
        return c[c.length / 2];
    }

    @Test
    void measureSingleVsBatchInsertFor50kRows() throws Exception {
        userId = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) "
                + "VALUES ('perf@example.com', 'x', 'ROLE_USER') RETURNING id", Long.class);
        byte[] file = fixture();

        long parseStart = System.nanoTime();
        ParseResult parsed = new DomesticCardCsvAdapter().parse(file);
        NormalizedImport n = IngestionNormalizer.normalize(userId, parsed, null, LocalDate.of(2026, 11, 25));
        long parseMs = (System.nanoTime() - parseStart) / 1_000_000;
        assertThat(n.rows()).hasSize(ROWS);

        timeInsert(n, false);   // 예열
        long[] single = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            single[i] = timeInsert(n, false);
        }
        timeInsert(n, true);    // 예열
        long[] batch = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            batch[i] = timeInsert(n, true);
        }

        // 전체 워커 경로(파일 읽기·파싱·정규화·단일 적재 트랜잭션·환불 매칭·COMPLETED·이벤트) 1회
        resetLedger();
        String filePath = storage.write(file);
        imports.insertPending(userId, "DOMESTIC_CARD", "perf.csv", "e".repeat(64), null, filePath, clock.instant());
        long workerStart = System.nanoTime();
        assertThat(worker.processNext()).isTrue();
        long workerMs = (System.nanoTime() - workerStart) / 1_000_000;
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches", String.class)).isEqualTo("COMPLETED");
        storage.deleteQuietly(filePath);

        String pg = jdbcTemplate.queryForObject("SELECT version()", String.class);
        List<String> lines = new ArrayList<>();
        lines.add("CSV 적재 성능 측정 (SPEC §7, D6) - 테스트 전용 DB, 가짜 데이터");
        lines.add("OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " / CPU 코어 "
                + Runtime.getRuntime().availableProcessors());
        lines.add("Java: " + System.getProperty("java.version"));
        lines.add("PostgreSQL: " + pg);
        lines.add("행 수: " + ROWS + " (가상 국내 카드 형식, 신규 행만, 빈 transactions 테이블에서 시작)");
        lines.add("SQL: INSERT ... ON CONFLICT (user_id, row_fingerprint) DO NOTHING, 한 트랜잭션(커밋 포함 측정)");
        lines.add("JDBC batch 크기: " + properties.jdbcBatchSize() + ", reWriteBatchedInserts: 기본값(false)");
        lines.add("측정: 모드마다 예열 1회 후 " + RUNS + "회, 단위 ms");
        lines.add("파싱+정규화 1회: " + parseMs);
        lines.add("단건 INSERT: " + Arrays.toString(single) + " 중앙값 " + median(single));
        lines.add("JDBC batch INSERT: " + Arrays.toString(batch) + " 중앙값 " + median(batch));
        lines.add("워커 전체 경로 1회(파일 읽기~COMPLETED): " + workerMs);
        Path out = Path.of("build", "reports", "import-performance.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, lines, StandardCharsets.UTF_8);
        lines.forEach(System.out::println);
    }
}
