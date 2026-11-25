package com.soloproject.backend.importbatch;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.ingestion.IngestionNormalizer;
import com.soloproject.backend.ingestion.InvalidFileFormatException;
import com.soloproject.backend.ingestion.NormalizedImport;
import com.soloproject.backend.ingestion.ParseResult;
import com.soloproject.backend.ingestion.TransactionIngestionAdapter;

import tools.jackson.databind.json.JsonMapper;

/**
 * CSV 적재 워커 (SPEC §2.5 ②~④). 자동 실행은 {@link ImportWorkerScheduler}, 테스트는 {@link #processNext()}를 직접 부른다.
 * <ul>
 *   <li>② 선점: 짧은 트랜잭션으로 PROCESSING + 새 claim_token + locked_until(앱 Clock + 10분), attempt_count + 1, 바로 커밋.</li>
 *   <li>4번째 선점(attempt_count &gt; maxAttempts)은 적재하지 않고 FAILED(MAX_ATTEMPTS_EXCEEDED).</li>
 *   <li>③-1 트랜잭션 밖에서 파일 읽기·파싱·정규화. 빈 파일 → FAILED(NO_DATA_ROWS), 실패율 50% 초과 → FAILED(FAILURE_RATE_EXCEEDED).</li>
 *   <li>③ 적재는 {@link ImportLoader}의 단일 트랜잭션. 도중 예외면 전부 롤백되고 import는 PROCESSING으로 남아
 *       선점 만료 후 다시 선점된다(강제 종료와 같은 복구 경로). 미래 날짜 기준일은 접수 시각(created_at)의 KST 날짜.</li>
 * </ul>
 * 로그에는 거래 description이나 파일 내용을 남기지 않는다 (AGENTS §5).
 */
@Component
public class ImportWorker {

    private static final Logger log = LoggerFactory.getLogger(ImportWorker.class);
    private static final int FAILED_ROWS_STORED = 100;

    private final ImportBatchRepository imports;
    private final ImportAdapters adapters;
    private final ImportFileStorage storage;
    private final ImportLoader loader;
    private final ImportProperties properties;
    private final TransactionTemplate tx;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public ImportWorker(ImportBatchRepository imports, ImportAdapters adapters, ImportFileStorage storage,
                        ImportLoader loader, ImportProperties properties, PlatformTransactionManager txManager,
                        JsonMapper jsonMapper, Clock clock) {
        this.imports = imports;
        this.adapters = adapters;
        this.storage = storage;
        this.loader = loader;
        this.properties = properties;
        this.tx = new TransactionTemplate(txManager);
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /** 처리할 import가 없을 때까지 하나씩 처리하고 처리한 건수를 돌려준다 */
    public int drain() {
        int n = 0;
        while (processNext()) {
            n++;
        }
        return n;
    }

    /** 하나를 선점해 처리한다. 선점할 것이 없으면 false */
    public boolean processNext() {
        Optional<ImportBatchRepository.Claimed> claimed = claim();
        if (claimed.isEmpty()) {
            return false;
        }
        process(claimed.get());
        return true;
    }

    /** ② 선점 트랜잭션 (바로 커밋) */
    public Optional<ImportBatchRepository.Claimed> claim() {
        return tx.execute(s -> imports.claimNext(now(), properties.lease()));
    }

    /** 선점한 import를 처리한다 (테스트가 선점 경합을 재현할 때 직접 부른다) */
    public void process(ImportBatchRepository.Claimed c) {
        if (c.attemptCount() > properties.maxAttempts()) {
            fail(c, null, 0, List.of(), "MAX_ATTEMPTS_EXCEEDED");
            return;
        }
        TransactionIngestionAdapter adapter = adapters.find(c.sourceType()).orElse(null);
        if (adapter == null) {
            fail(c, null, 0, List.of(), "UNSUPPORTED_SOURCE_TYPE");
            return;
        }
        ParseResult parsed;
        try {
            parsed = adapter.parse(storage.read(c.filePath()));
        } catch (IOException e) {
            fail(c, null, 0, List.of(), "FILE_UNAVAILABLE");
            return;
        } catch (InvalidFileFormatException e) {
            fail(c, null, 0, List.of(), "INVALID_FILE_FORMAT");
            return;
        }
        LocalDate referenceDate = c.createdAt().atZone(TimeConfig.BUSINESS_ZONE).toLocalDate();
        NormalizedImport normalized = IngestionNormalizer.normalize(c.userId(), parsed, c.exchangeRate(),
                referenceDate);
        if (normalized.totalRows() == 0) {
            fail(c, 0, 0, List.of(), "NO_DATA_ROWS");
            return;
        }
        if (normalized.exceedsFailureThreshold() || normalized.rows().isEmpty()) {
            fail(c, normalized.totalRows(), normalized.failedCount(), normalized.failures().stream()
                    .limit(FAILED_ROWS_STORED).map(ImportLoader::failedRow).toList(), "FAILURE_RATE_EXCEEDED");
            return;
        }
        try {
            ImportLoader.LoadResult r = loader.load(c, normalized);
            log.info("import completed id={} inserted={} skipped={} refundMatched={} failed={}", c.id(),
                    r.insertedCount(), r.skippedDuplicateCount(), r.refundMatchedCount(), normalized.failedCount());
        } catch (LostClaimException e) {
            log.info("import claim lost id={} (another worker owns it)", c.id());
        } catch (RuntimeException e) {
            // 롤백됨. PROCESSING으로 남고 선점 만료 후 재시도된다 (attempt_count로 최대 3회)
            log.warn("import load failed id={} attempt={} type={}", c.id(), c.attemptCount(), e.getClass().getName());
        }
    }

    private void fail(ImportBatchRepository.Claimed c, Integer totalRows, int failedCount,
                      List<Map<String, Object>> failedRows, String error) {
        Integer updated = tx.execute(s -> imports.markFailed(c.id(), c.token(), now(), totalRows, failedCount,
                jsonMapper.writeValueAsString(failedRows), error));
        if (updated == null || updated != 1) {
            log.info("import claim lost while failing id={}", c.id());
        } else {
            log.info("import failed id={} reason={}", c.id(), error);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
