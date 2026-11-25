package com.soloproject.backend.importbatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * 업로드 파일 정리 (SPEC §2.5 ⑤, D4). <b>자동 실행 주기는 P5에서 정한다</b> — 지금은 메서드와 테스트만 있다.
 * <ul>
 *   <li>어떤 import도 가리키지 않고 마지막 수정 후 1일이 지난 파일: 삭제 (접수 커밋 전에 서버가 죽은 경우 등).</li>
 *   <li>COMPLETED·FAILED 후 7일이 지난 파일: 삭제. import 행과 file_path 값은 남긴다.</li>
 *   <li>PENDING·PROCESSING import의 파일, 기간이 지나지 않은 파일: 지우지 않는다.</li>
 * </ul>
 */
@Component
public class ImportFileCleaner {

    static final Duration ORPHAN_AGE = Duration.ofDays(1);
    static final Duration FINISHED_RETENTION = Duration.ofDays(7);

    private final ImportFileStorage storage;
    private final ImportBatchRepository imports;
    private final Clock clock;

    public ImportFileCleaner(ImportFileStorage storage, ImportBatchRepository imports, Clock clock) {
        this.storage = storage;
        this.imports = imports;
        this.clock = clock;
    }

    /** 지운 파일 수 */
    public int purge() {
        Instant now = clock.instant();
        int deleted = 0;
        for (ImportFileStorage.StoredFile f : storage.list()) {
            Optional<ImportBatchRepository.FileOwner> owner = imports.findFileOwner(f.name());
            boolean delete;
            if (owner.isEmpty()) {
                delete = !f.lastModified().plus(ORPHAN_AGE).isAfter(now);
            } else {
                String status = owner.get().status();
                Instant completedAt = owner.get().completedAt();
                delete = ("COMPLETED".equals(status) || "FAILED".equals(status)) && completedAt != null
                        && !completedAt.plus(FINISHED_RETENTION).isAfter(now);
            }
            if (delete && storage.deleteQuietly(f.name())) {
                deleted++;
            }
        }
        return deleted;
    }
}
