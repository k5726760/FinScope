package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * 업로드 파일 정리 안전성 (P5 5-8 M10). 전용 임시 디렉터리와 테스트가 만든 가짜 파일만 쓴다(실제 업로드·P3 사본·D1·외부 로그는 건드리지 않는다).
 * 폴더 링크는 실제로 만들어 확인한다: Windows는 junction({@code mklink /J}), 그 밖의 OS는 심볼릭 링크.
 */
class UploadCleanupSafetyIntegrationTest extends PostgresIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-11-27T18:30:00Z");

    @TempDir
    Path temp;

    /**
     * 정상 저장 폴더는 실제 경로로 시작한다. Windows 임시 폴더가 짧은 이름(8.3, 예: {@code RUNNER~1})이면 저장소가 설정 경로와
     * 실제 경로가 다르다고 보고 아무것도 정리하지 않기 때문이다. 링크를 거친 비정상 경로는 각 테스트가 직접 만든다.
     */
    @BeforeEach
    void useRealTempPath() throws IOException {
        temp = temp.toRealPath();
    }

    private ImportFileStorage storage(Path root) {
        return new ImportFileStorage(new ImportProperties(root.toString(), Duration.ofMinutes(10), 3, 1000,
                new ImportProperties.Worker(false, Duration.ofSeconds(2))));
    }

    private ImportFileCleaner cleaner(ImportFileStorage s, ImportBatchRepository repo) {
        return new ImportFileCleaner(s, repo, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));
    }

    private void age(Path root, String name, Duration age) throws IOException {
        Files.setLastModifiedTime(root.resolve(name), FileTime.from(NOW.minus(age)));
    }

    private long user() {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class,
                UUID.randomUUID() + "@example.com");
    }

    private void owner(long u, String file, String status, Instant completedAt) {
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    claim_token, locked_until, completed_at, exchange_rate, period_start, period_end)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, ?, ?, CASE WHEN ? = 'PROCESSING' THEN gen_random_uuid() END,
                    CASE WHEN ? = 'PROCESSING' THEN now() + interval '10 minutes' END, ?, 1345,
                    CASE WHEN ? = 'COMPLETED' THEN DATE '2019-01-01' END, CASE WHEN ? = 'COMPLETED' THEN DATE '2019-01-31' END)""",
                u, UUID.randomUUID().toString().replace("-", "").repeat(2), file, status, status, status,
                completedAt == null ? null : Timestamp.from(completedAt), status, status);
    }

    /** 폴더 링크를 실제로 만든다. 성공이면 0 */
    private static int createDirectoryLink(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            Files.createSymbolicLink(link, target);
            return 0;
        }
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor(10, TimeUnit.SECONDS);
        return p.exitValue();
    }

    @Test
    void onlyOldManagedRegularFilesWithoutActiveOwnersAreDeleted() throws Exception {
        Path root = Files.createDirectories(temp.resolve("store"));
        ImportFileStorage s = storage(root);
        ImportBatchRepository repo = new ImportBatchRepository(jdbcTemplate);
        long u = user();
        String oldOrphan = s.write(new byte[] {1});
        String youngOrphan = s.write(new byte[] {2});
        String doneOld = s.write(new byte[] {3});
        String doneRecent = s.write(new byte[] {4});
        String processing = s.write(new byte[] {5});
        String failedOld = s.write(new byte[] {6});
        age(root, oldOrphan, Duration.ofDays(1));                                        // 정확히 1일: 지운다
        age(root, youngOrphan, Duration.ofDays(1).minusSeconds(1));
        age(root, processing, Duration.ofDays(30));
        owner(u, doneOld, "COMPLETED", NOW.minus(Duration.ofDays(7)));
        owner(u, doneRecent, "COMPLETED", NOW.minus(Duration.ofDays(6)));
        owner(u, processing, "PROCESSING", null);
        owner(u, failedOld, "FAILED", NOW.minus(Duration.ofDays(8)));
        Files.writeString(root.resolve("notes.txt"), "x");                               // 서버가 만든 이름이 아님
        Files.writeString(root.resolve(UUID.randomUUID().toString().toUpperCase() + ".csv"), "x");
        Files.createDirectory(root.resolve(UUID.randomUUID() + ".csv"));                  // 디렉터리
        Path outside = Files.createDirectories(temp.resolve("outside"));
        Files.writeString(outside.resolve("keep.csv"), "precious");
        String junctionName = UUID.randomUUID() + ".csv";
        assertThat(createDirectoryLink(root.resolve(junctionName), outside)).isZero();   // 실제 junction 또는 심볼릭 링크
        assertThat(root.resolve(junctionName).toRealPath()).isEqualTo(outside);          // 저장 폴더 밖을 가리킨다
        for (Path p : List.of(root.resolve("notes.txt"))) {
            Files.setLastModifiedTime(p, FileTime.from(NOW.minus(Duration.ofDays(10))));
        }

        int deleted = cleaner(s, repo).purge();
        assertThat(deleted).isEqualTo(3);
        assertThat(Files.exists(root.resolve(oldOrphan))).isFalse();
        assertThat(Files.exists(root.resolve(doneOld))).isFalse();
        assertThat(Files.exists(root.resolve(failedOld))).isFalse();
        assertThat(Files.exists(root.resolve(youngOrphan))).isTrue();
        assertThat(Files.exists(root.resolve(doneRecent))).isTrue();
        assertThat(Files.exists(root.resolve(processing))).isTrue();
        assertThat(Files.exists(root.resolve("notes.txt"))).isTrue();
        assertThat(Files.exists(root.resolve(junctionName), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.readString(outside.resolve("keep.csv"))).isEqualTo("precious");  // junction 너머는 그대로
        assertThat(s.cleanupView().skipped()).isEqualTo(4);   // txt·대문자·디렉터리·junction
        assertThatThrownBy(() -> s.resolve("../escape.csv")).isInstanceOf(IllegalArgumentException.class);
        assertThat(s.deleteForCleanup("../" + oldOrphan, NOW)).isFalse();
    }

    @Test
    void aStorageRootReachedThroughAJunctionIsNotCleanedAtAll() throws Exception {
        Path real = Files.createDirectories(temp.resolve("real"));
        Path link = temp.resolve("link");
        assertThat(createDirectoryLink(link, real)).isZero();
        assertThat(link.toRealPath()).isEqualTo(real);
        ImportFileStorage viaLink = storage(link);
        String f = viaLink.write(new byte[] {1});
        Files.setLastModifiedTime(real.resolve(f), FileTime.from(NOW.minus(Duration.ofDays(3))));
        assertThat(viaLink.cleanupView().rootSafe()).isFalse();
        assertThat(cleaner(viaLink, new ImportBatchRepository(jdbcTemplate)).purge()).isZero();
        assertThat(Files.exists(real.resolve(f))).isTrue();                              // 판단할 수 없으면 지우지 않는다
    }

    @Test
    void aDatabaseErrorStopsTheRunWithoutTreatingFilesAsOrphans() throws Exception {
        Path root = Files.createDirectories(temp.resolve("db"));
        ImportFileStorage s = storage(root);
        String f = s.write(new byte[] {1});
        age(root, f, Duration.ofDays(5));
        ImportBatchRepository broken = new ImportBatchRepository(jdbcTemplate) {
            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                throw new DataAccessResourceFailureException("db down");
            }
        };
        assertThatThrownBy(() -> cleaner(s, broken).purge()).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(Files.exists(root.resolve(f))).isTrue();
    }

    @Test
    void aFileChangedAfterListingOrClaimedBeforeDeletionIsKept() throws Exception {
        Path root = Files.createDirectories(temp.resolve("race"));
        ImportFileStorage s = storage(root);
        long u = user();
        String f = s.write(new byte[] {1});
        age(root, f, Duration.ofDays(5));
        Instant listed = s.cleanupView().files().getFirst().lastModified();
        Files.writeString(root.resolve(f), "changed");                                   // 목록 뒤 다시 쓰임
        assertThat(s.deleteForCleanup(f, listed)).isFalse();
        age(root, f, Duration.ofDays(5));
        // 일괄 조회 뒤, 삭제 직전 재조회 사이에 import가 생긴 경우
        ImportBatchRepository late = new ImportBatchRepository(jdbcTemplate) {
            private int calls;

            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                if (++calls == 2) {
                    owner(u, f, "PENDING", null);
                }
                return super.findFileOwners(filePaths);
            }
        };
        assertThat(cleaner(s, late).purge()).isZero();
        assertThat(Files.exists(root.resolve(f))).isTrue();
    }
}
