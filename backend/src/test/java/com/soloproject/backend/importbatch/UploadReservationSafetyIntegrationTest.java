package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * 접수 중 업로드 파일 보호 (P5 5-8 보완 A). 실제 24시간을 기다리지 않고 정리 배치 Clock·파일 수정 시각·DB 행 잠금으로 재현한다.
 * 파일은 전용 임시 디렉터리 또는 테스트 전용 저장 폴더(build/test-import-storage)에서 테스트가 직접 만든 가짜 파일만 쓴다.
 */
class UploadReservationSafetyIntegrationTest extends ImportTestSupport {

    /** 정리 배치가 보는 "지금": 파일 수정 시각을 이보다 며칠 앞으로 돌려 하루 넘게 걸린 업로드를 만든다 */
    private static final Instant CLEANUP_NOW = Instant.parse("2026-12-10T00:00:00Z");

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

    /** 접수가 폴더를 만들기 전에 목록을 읽는 테스트가 있어, 다른 테스트가 먼저 만들어 두었다고 가정하지 않고 직접 만든다. */
    @BeforeEach
    void createTestStorageDir() throws IOException {
        Files.createDirectories(storageDir());
    }

    private ImportFileStorage tempStorage(Path root) {
        return new ImportFileStorage(new ImportProperties(root.toString(), Duration.ofMinutes(10), 3, 1000,
                new ImportProperties.Worker(false, Duration.ofSeconds(2))));
    }

    private ImportFileCleaner cleaner(ImportFileStorage s, ImportBatchRepository repo) {
        return new ImportFileCleaner(s, repo, Clock.fixed(CLEANUP_NOW, ZoneOffset.UTC));
    }

    private ImportBatchRepository repo() {
        return new ImportBatchRepository(jdbcTemplate);
    }

    private static void age(Path file, Duration age) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(CLEANUP_NOW.minus(age)));
    }

    private long plainUser() {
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

    private Path storageDir() {
        return storage.resolve("x.csv").getParent();
    }

    private List<Path> dataFiles() throws IOException {
        try (Stream<Path> s = Files.list(storageDir())) {
            return s.filter(p -> ImportFileStorage.MANAGED_NAME.matcher(p.getFileName().toString()).matches()).toList();
        }
    }

    // ------------------------------------------------------------------ 저장소 단위 (전용 임시 디렉터리)

    @Test
    void aFileStillBeingWrittenForMoreThanADayIsNotDeleted() throws Exception {
        Path root = Files.createDirectories(temp.resolve("writing"));
        ImportFileStorage s = tempStorage(root);
        try (ImportFileStorage.Reservation r = s.reserve()) {
            Path data = root.resolve(r.name());
            assertThat(Files.size(data)).isZero();                                        // 쓰기 시작 전(빈 파일)
            assertThat(Files.exists(root.resolve(r.name() + ImportFileStorage.LOCK_SUFFIX))).isTrue();
            age(data, Duration.ofDays(3));                                                // 하루 넘게 걸리는 업로드
            assertThat(cleaner(s, repo()).purge()).isZero();
            assertThat(Files.exists(data)).isTrue();
            r.write(new byte[] {1, 2, 3});
            age(data, Duration.ofDays(3));
            assertThat(cleaner(s, repo()).purge()).isZero();
            assertThat(Files.readAllBytes(data)).containsExactly(1, 2, 3);
        }
    }

    @Test
    void aReservedFileWithNoCommittedImportSurvivesBothLookupsAndBecomesAnOrphanOnlyAfterRelease() throws Exception {
        Path root = Files.createDirectories(temp.resolve("pending-db"));
        ImportFileStorage s = tempStorage(root);
        ImportFileStorage.Reservation r = s.reserve();
        r.write(new byte[] {1});
        Path data = root.resolve(r.name());
        age(data, Duration.ofDays(5));
        int[] lookups = {0};
        ImportBatchRepository counting = new ImportBatchRepository(jdbcTemplate) {
            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                lookups[0]++;
                return super.findFileOwners(filePaths);
            }
        };
        assertThat(cleaner(s, counting).purge()).isZero();
        assertThat(lookups[0]).isEqualTo(1);              // 예약을 보고 재조회·삭제 단계로 가지 않았다
        assertThat(Files.exists(data)).isTrue();
        // 접수가 롤백되고 자기 삭제까지 실패한 경우: 예약이 풀린 뒤에는 실제 고아다
        r.close();
        assertThat(s.isReserved(r.name())).isFalse();
        assertThat(Files.exists(root.resolve(r.name() + ImportFileStorage.LOCK_SUFFIX))).isFalse();
        assertThat(cleaner(s, repo()).purge()).isEqualTo(1);
        assertThat(Files.exists(data)).isFalse();
    }

    @Test
    void aCommitLandingBetweenTheBatchLookupAndTheDeletionKeepsTheFile() throws Exception {
        Path root = Files.createDirectories(temp.resolve("commit-race"));
        ImportFileStorage s = tempStorage(root);
        long u = plainUser();
        ImportFileStorage.Reservation r = s.reserve();
        r.write(new byte[] {1});
        Path data = root.resolve(r.name());
        age(data, Duration.ofDays(5));
        // 일괄 조회는 "소유 없음"을 보고, 그 직후 접수 트랜잭션이 커밋되고 예약이 풀린다
        ImportBatchRepository racing = new ImportBatchRepository(jdbcTemplate) {
            private int calls;

            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                Map<String, List<FileOwner>> seen = super.findFileOwners(filePaths);
                if (++calls == 1) {
                    owner(u, r.name(), "PENDING", null);
                    r.close();
                }
                return seen;
            }
        };
        assertThat(cleaner(s, racing).purge()).isZero();
        assertThat(Files.exists(data)).isTrue();                                          // 보유권을 쥔 뒤 재조회가 PENDING을 봤다
    }

    @Test
    void anotherInstanceHoldingTheReservationLockBlocksDeletion() throws Exception {
        Path root = Files.createDirectories(temp.resolve("other-instance"));
        ImportFileStorage mine = tempStorage(root);
        ImportFileStorage other = tempStorage(root);                                      // 같은 폴더를 쓰는 다른 인스턴스
        try (ImportFileStorage.Reservation r = other.reserve()) {
            r.write(new byte[] {1});
            age(root.resolve(r.name()), Duration.ofDays(5));
            assertThat(mine.isReserved(r.name())).isFalse();                              // 이 인스턴스의 메모리에는 없다
            assertThat(mine.holdForCleanup(r.name())).isEmpty();                          // 잠금 파일로 막힌다
            assertThat(cleaner(mine, repo()).purge()).isZero();
            assertThat(Files.exists(root.resolve(r.name()))).isTrue();
        }
        // 외부에서 직접 잡은 OS 잠금도 같다 (다른 프로세스 흉내, 별도 폴더)
        Path root2 = Files.createDirectories(temp.resolve("external-lock"));
        ImportFileStorage mine2 = tempStorage(root2);
        String name = UUID.randomUUID() + ".csv";
        Files.write(root2.resolve(name), new byte[] {9});
        age(root2.resolve(name), Duration.ofDays(5));
        try (FileChannel ch = FileChannel.open(root2.resolve(name + ImportFileStorage.LOCK_SUFFIX),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); FileLock held = ch.lock()) {
            assertThat(held.isValid()).isTrue();
            assertThat(cleaner(mine2, repo()).purge()).isZero();
            assertThat(Files.exists(root2.resolve(name))).isTrue();
        }
        assertThat(cleaner(mine2, repo()).purge()).isEqualTo(1);                          // 잠금이 풀리면 실제 고아
    }

    @Test
    void aLockFileLeftByAProcessThatDiedIsNotAProtection() throws Exception {
        Path root = Files.createDirectories(temp.resolve("crashed"));
        ImportFileStorage s = tempStorage(root);
        String name = UUID.randomUUID() + ".csv";
        Files.write(root.resolve(name), new byte[] {1});
        Files.write(root.resolve(name + ImportFileStorage.LOCK_SUFFIX), new byte[0]);    // 잠금 없이 남은 옆 파일
        age(root.resolve(name), Duration.ofDays(1).minusSeconds(1));
        assertThat(cleaner(s, repo()).purge()).isZero();                                  // 1일 전이면 그대로
        age(root.resolve(name), Duration.ofDays(1));
        assertThat(cleaner(s, repo()).purge()).isEqualTo(1);
        assertThat(Files.exists(root.resolve(name))).isFalse();
        assertThat(Files.exists(root.resolve(name + ImportFileStorage.LOCK_SUFFIX))).isFalse();
    }

    @Test
    void activeImportsAreProtectedAndFinishedOnesFollowTheSevenDayRule() throws Exception {
        Path root = Files.createDirectories(temp.resolve("states"));
        ImportFileStorage s = tempStorage(root);
        long u = plainUser();
        long u2 = plainUser();                                                            // 사용자당 진행 중 import 1건 (uq_import_in_progress)
        String pending = s.write(new byte[] {1});
        String processing = s.write(new byte[] {2});
        String completed = s.write(new byte[] {3});
        String failed = s.write(new byte[] {4});
        String completedRecent = s.write(new byte[] {5});
        for (String f : List.of(pending, processing, completed, failed, completedRecent)) {
            age(root.resolve(f), Duration.ofDays(60));
        }
        owner(u, pending, "PENDING", null);
        owner(u2, processing, "PROCESSING", null);
        owner(u, completed, "COMPLETED", CLEANUP_NOW.minus(Duration.ofDays(7)));
        owner(u, failed, "FAILED", CLEANUP_NOW.minus(Duration.ofDays(30)));
        owner(u, completedRecent, "COMPLETED", CLEANUP_NOW.minus(Duration.ofDays(7)).plusSeconds(1));
        assertThat(cleaner(s, repo()).purge()).isEqualTo(2);
        assertThat(Files.exists(root.resolve(pending))).isTrue();
        assertThat(Files.exists(root.resolve(processing))).isTrue();
        assertThat(Files.exists(root.resolve(completedRecent))).isTrue();
        assertThat(Files.exists(root.resolve(completed))).isFalse();
        assertThat(Files.exists(root.resolve(failed))).isFalse();
    }

    @Test
    void aDatabaseErrorDuringTheFinalRecheckDeletesNothingAndReleasesTheHold() throws Exception {
        Path root = Files.createDirectories(temp.resolve("db-error"));
        ImportFileStorage s = tempStorage(root);
        String f = s.write(new byte[] {1});
        Files.write(root.resolve(f + ImportFileStorage.LOCK_SUFFIX), new byte[0]);
        age(root.resolve(f), Duration.ofDays(5));
        ImportBatchRepository failsOnRecheck = new ImportBatchRepository(jdbcTemplate) {
            private int calls;

            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                if (++calls == 2) {
                    throw new DataAccessResourceFailureException("db down");
                }
                return super.findFileOwners(filePaths);
            }
        };
        assertThatThrownBy(() -> cleaner(s, failsOnRecheck).purge())
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(Files.exists(root.resolve(f))).isTrue();
        assertThat(s.holdForCleanup(f)).isPresent();                                      // 보유권이 풀려 있다
    }

    @Test
    void protectedFilesSortedFirstDoNotStarveLaterOrphansUnderTheInspectLimit() throws Exception {
        Path root = Files.createDirectories(temp.resolve("starve"));
        ImportFileStorage s = tempStorage(root);
        long[] users = {plainUser(), plainUser(), plainUser()};
        for (int i = 0; i < 3; i++) {                                                    // 이름순 맨 앞, 계속 보호(PENDING)
            String name = "00000000-0000-4000-8000-00000000000" + i + ".csv";
            Files.write(root.resolve(name), new byte[] {1});
            age(root.resolve(name), Duration.ofDays(60));
            owner(users[i], name, "PENDING", null);
        }
        String orphan = "ffffffff-ffff-4fff-8fff-ffffffffffff.csv";                      // 이름순 맨 뒤
        Files.write(root.resolve(orphan), new byte[] {2});
        age(root.resolve(orphan), Duration.ofDays(60));
        boolean gone = false;
        for (int day = 0; day < 20 && !gone; day++) {
            Clock c = Clock.fixed(CLEANUP_NOW.plus(Duration.ofDays(day)), ZoneOffset.UTC);
            new ImportFileCleaner(s, repo(), c).purge(3);                                // 검사 상한 3 < 파일 4
            gone = !Files.exists(root.resolve(orphan));
        }
        assertThat(gone).isTrue();
        assertThat(ImportFileCleaner.rotated(s.cleanupView().files(), CLEANUP_NOW)).hasSize(3);   // 보호 파일 그대로
    }

    // ------------------------------------------------------------------ 실제 업로드 API (DB 등록 지연)

    /** 같은 키의 멱등성 행을 다른 트랜잭션이 잡고 있어, 업로드의 접수 INSERT가 커밋·롤백까지 기다린다 */
    private Connection blockIdempotencyKey(long userId, String key) throws Exception {
        Connection c = dataSource.getConnection();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, response_status, response_body, expires_at)
                VALUES (?, ?, ?, 202, '{"importId": 0}'::jsonb, now() + interval '1 day')""")) {
            ps.setLong(1, userId);
            ps.setString(2, key);
            ps.setString(3, "f".repeat(64));
            ps.executeUpdate();
        }
        return c;
    }

    private Path awaitBlockedUpload() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            List<Path> files = dataFiles();
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*)::int FROM pg_locks WHERE NOT granted",
                    Integer.class);
            if (files.size() == 1 && waiting != null && waiting > 0) {
                return files.getFirst();
            }
            Thread.sleep(20);
        }
        throw new AssertionError("upload did not reach the blocked acceptance");
    }

    @Test
    void aDatabaseRegistrationDelayedForDaysKeepsTheFileAndTheCommittedImportOwnsIt() throws Exception {
        String token = login("delay-commit@example.com");
        long u = userId("delay-commit@example.com");
        String key = UUID.randomUUID().toString();
        ImportFileCleaner farFuture = cleaner(storage, repo());
        Path data;
        CompletableFuture<Res> upload;
        try (Connection blocker = blockIdempotencyKey(u, key)) {
            upload = CompletableFuture.supplyAsync(() -> uploadKaggle(token, key, "a.csv",
                    kaggle("1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card"), "1345"));
            data = awaitBlockedUpload();
            age(data, Duration.ofDays(3));                                                // 파일은 3일 전에 다 써졌다
            assertThat(storage.isReserved(data.getFileName().toString())).isTrue();
            assertThat(farFuture.purge()).isZero();
            assertThat(Files.exists(data)).isTrue();
            blocker.rollback();                                                           // 접수 진행 → 커밋
        }
        Res res = upload.get(10, TimeUnit.SECONDS);
        assertThat(res.status()).isEqualTo(202);
        String name = data.getFileName().toString();
        assertThat(storage.isReserved(name)).isFalse();
        assertThat(Files.exists(storageDir().resolve(name + ImportFileStorage.LOCK_SUFFIX))).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches WHERE file_path = ?", String.class,
                name)).isEqualTo("PENDING");
        age(data, Duration.ofDays(30));
        assertThat(farFuture.purge()).isZero();                                           // PENDING 보호
        assertThat(Files.exists(data)).isTrue();
        assertThat(worker.drain()).isEqualTo(1);                                          // 실제 적재 (워커가 같은 파일을 읽는다)
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_batches WHERE file_path = ?", String.class,
                name)).isEqualTo("COMPLETED");
        assertThat(Files.exists(data)).isTrue();
    }

    @Test
    void aDelayedRegistrationThatRollsBackRemovesItsOwnFileAndLeavesNoReservation() throws Exception {
        String token = login("delay-rollback@example.com");
        long u = userId("delay-rollback@example.com");
        String key = UUID.randomUUID().toString();
        Path data;
        CompletableFuture<Res> upload;
        try (Connection blocker = blockIdempotencyKey(u, key)) {
            upload = CompletableFuture.supplyAsync(() -> uploadKaggle(token, key, "a.csv",
                    kaggle("1/2/2018,Amazon,12.12,debit,Shopping,Platinum Card"), "1345"));
            data = awaitBlockedUpload();
            age(data, Duration.ofDays(3));
            assertThat(cleaner(storage, repo()).purge()).isZero();
            assertThat(Files.exists(data)).isTrue();
            blocker.commit();                                                             // 다른 요청 해시로 키가 커밋된다
        }
        Res res = upload.get(10, TimeUnit.SECONDS);
        assertThat(res.status()).isEqualTo(409);                                          // 접수 롤백
        String name = data.getFileName().toString();
        assertThat(Files.exists(data)).isFalse();                                         // 업로드가 자기 파일을 지웠다
        assertThat(storage.isReserved(name)).isFalse();
        assertThat(Files.exists(storageDir().resolve(name + ImportFileStorage.LOCK_SUFFIX))).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*)::int FROM import_batches WHERE user_id = ?",
                Integer.class, u)).isZero();
    }
}
