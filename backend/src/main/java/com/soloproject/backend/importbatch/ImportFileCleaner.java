package com.soloproject.backend.importbatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 업로드 파일 정리 (SPEC §2.5 ⑤, D4, P5 5-8 M10). 자동 실행은 유지보수 스케줄러(매일 03:30 KST, 기본 비활성)가 한다.
 * <ul>
 *   <li>어떤 import도 가리키지 않고 마지막 수정 후 1일이 지난 파일: 삭제 (접수 커밋 전에 서버가 죽은 경우 등).</li>
 *   <li>모든 소유 import가 COMPLETED·FAILED이고 완료 후 7일이 지난 파일: 삭제. import 행과 file_path 값은 남긴다.</li>
 *   <li>PENDING·PROCESSING import의 파일, 기간이 지나지 않은 파일: 지우지 않는다.</li>
 * </ul>
 * 안전 규칙(5-8): 저장 폴더 실제 경로 확인({@link ImportFileStorage#cleanupView}), 서버 이름 형식·일반 파일만, 소유 상태는 한 번에
 * 조회한 뒤 <b>지우기 직전에 다시 조회</b>, 삭제 직전 파일 상태 재확인({@link ImportFileStorage#deleteForCleanup}). DB 오류는 실행을
 * 끝낸다(그 파일을 고아로 보지 않는다). 파일별 삭제 실패는 기록만 하고 다음 실행에서 다시 본다.
 * <p>
 * 접수 중 보호(5-8 보완 A): 업로드 요청은 파일을 만들기 전에 이름을 예약하고 접수 트랜잭션과 자기 정리가 끝날 때까지 쥔다
 * ({@link ImportFileStorage#reserve}). 정리 배치는 예약된 파일을 경과 시간과 상관없이 건너뛰고, 예약이 없음을 확인한
 * 보유권({@link ImportFileStorage#holdForCleanup})을 쥔 채로 재조회·삭제한다. 그래서 파일 쓰기·DB 등록이 하루 넘게 걸려도,
 * 커밋과 정리가 겹쳐도 접수 중인 파일은 지워지지 않는다. 1일 기준은 이제 "접수가 끝났는데 import가 없는 파일"(접수 롤백 후 자기 삭제
 * 실패, 서버 종료로 남은 파일)에만 쓰인다.
 * 공유 파일시스템·외부 프로세스의 경로 교체·잠금 파일 조작은 지원 범위 밖이다.
 */
@Component
public class ImportFileCleaner {

    private static final Logger log = LoggerFactory.getLogger(ImportFileCleaner.class);
    static final Duration ORPHAN_AGE = Duration.ofDays(1);
    static final Duration FINISHED_RETENTION = Duration.ofDays(7);
    static final int OWNER_CHUNK = 500;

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
        return purge(Integer.MAX_VALUE);
    }

    /** @param maxFiles 이번 실행에서 검사할 최대 파일 수 */
    public int purge(int maxFiles) {
        ImportFileStorage.CleanupView view = storage.cleanupView();
        if (!view.rootSafe()) {
            return 0;   // 안전성을 판단할 수 없으면 지우지 않는다
        }
        Instant now = clock.instant();
        List<ImportFileStorage.StoredFile> files = rotated(view.files(), now).stream().limit(Math.max(0, maxFiles)).toList();
        int deleted = 0;
        int failed = 0;
        int reservedSkipped = 0;
        for (int i = 0; i < files.size(); i += OWNER_CHUNK) {
            List<ImportFileStorage.StoredFile> chunk = files.subList(i, Math.min(files.size(), i + OWNER_CHUNK));
            Map<String, List<ImportBatchRepository.FileOwner>> owners = imports.findFileOwners(
                    chunk.stream().map(ImportFileStorage.StoredFile::name).toList());
            for (ImportFileStorage.StoredFile f : chunk) {
                if (!deletable(f, owners.getOrDefault(f.name(), List.of()), now)) {
                    continue;
                }
                // 접수 중(예약된) 파일은 경과 시간·DB 상태와 상관없이 건드리지 않는다 (5-8 보완 A).
                // 보유권을 얻었다면 그 파일의 접수는 끝났다(커밋 또는 롤백 후 자기 정리까지). 보유권을 쥔 채로 재조회·삭제한다.
                java.util.Optional<ImportFileStorage.CleanupHold> hold = storage.holdForCleanup(f.name());
                if (hold.isEmpty()) {
                    reservedSkipped++;
                    continue;
                }
                try {
                    // 지우기 직전 소유 상태를 다시 본다 (조회 이후 커밋된 import, 상태 변화)
                    List<ImportBatchRepository.FileOwner> again = new ArrayList<>(
                            imports.findFileOwners(List.of(f.name())).getOrDefault(f.name(), List.of()));
                    if (!deletable(f, again, now)) {
                        continue;
                    }
                    if (storage.deleteForCleanup(f.name(), f.lastModified())) {
                        storage.deleteLockFileQuietly(f.name());
                        deleted++;
                    } else {
                        failed++;
                    }
                } finally {
                    hold.get().close();
                }
            }
        }
        log.info("upload cleanup inspected={} deleted={} notDeleted={} reserved={} skippedEntries={}", files.size(),
                deleted, failed, reservedSkipped, view.skipped());
        return deleted;
    }

    /**
     * 기아 방지 (5-8 보완): 이름순으로 정렬한 뒤 실행 날짜로 정한 위치부터 한 바퀴 돈다. 검사 상한보다 파일이 많을 때 보호 중인
     * 앞쪽 파일 때문에 뒤쪽 파일이 영원히 검사되지 않는 일을 막는다(커서를 저장하지 않는다, 안전 배치와 같은 방식).
     */
    static List<ImportFileStorage.StoredFile> rotated(List<ImportFileStorage.StoredFile> files, Instant now) {
        if (files.size() < 2) {
            return files;
        }
        List<ImportFileStorage.StoredFile> sorted = new ArrayList<>(files);
        sorted.sort(java.util.Comparator.comparing(ImportFileStorage.StoredFile::name));
        long day = java.time.LocalDate.ofInstant(now, com.soloproject.backend.global.config.TimeConfig.BUSINESS_ZONE)
                .toEpochDay();
        int start = (int) Math.floorMod(day * 2_654_435_761L, (long) sorted.size());
        List<ImportFileStorage.StoredFile> out = new ArrayList<>(sorted.subList(start, sorted.size()));
        out.addAll(sorted.subList(0, start));
        return out;
    }

    private static boolean deletable(ImportFileStorage.StoredFile f, List<ImportBatchRepository.FileOwner> owners,
                                     Instant now) {
        if (owners.isEmpty()) {
            return !f.lastModified().plus(ORPHAN_AGE).isAfter(now);
        }
        for (ImportBatchRepository.FileOwner o : owners) {
            boolean finished = "COMPLETED".equals(o.status()) || "FAILED".equals(o.status());
            if (!finished || o.completedAt() == null || o.completedAt().plus(FINISHED_RETENTION).isAfter(now)) {
                return false;
            }
        }
        return true;
    }
}
