package com.soloproject.backend.importbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * P5 최종 보완 B (2026-12-01 사용자 승인): 업로드 예약 잠금을 <b>실제 별도 Java 프로세스</b>가 쥔 상태에서 이 테스트 JVM의 실제
 * {@link ImportFileCleaner}가 어떻게 동작하는지 본다. 자식 프로세스({@link UploadLockChildProcess})는 같은 JDK로 띄우고 실제
 * {@link ImportFileStorage}의 예약·쓰기·닫기만 한다(DB 접속 없음). 부모 쪽 저장소 인스턴스는 메모리 예약 목록이 비어 있으므로
 * 보호는 옆 파일 {@code {name}.lock}의 OS 잠금으로만 이루어진다. 같은 JVM의 겹친 잠금 예외 경로({@code OverlappingFileLockException},
 * 기존 {@code UploadReservationSafetyIntegrationTest})와 달리 여기서는 다른 프로세스 잠금에 대해 {@code tryLock()}이 null을 돌려주는
 * 분기를 실제로 지난다.
 * <p>
 * 범위: DB 소유(import_batches)는 부모 테스트가 직접 넣는다. 그래서 이 테스트는 "여러 프로세스의 업로드 API 전체"가 아니라
 * 파일 예약 잠금과 정리 배치의 프로세스 간 계약을 검증한다(실제 접수 트랜잭션 경쟁은 기존 같은 JVM API 테스트가 본다).
 * 지원 범위는 신뢰된 로컬 저장소다(공유 파일시스템·외부 조작은 범위 밖). 파일은 {@code build/} 아래 전용 폴더에서 테스트가 만든
 * 가짜 파일만 쓰고, 프로세스는 이 테스트가 만든 자식만 종료한다. 대기는 신호·상태 확인과 제한 시간으로만 한다.
 */
class UploadCrossProcessLockIntegrationTest extends PostgresIntegrationTest {

    private static final Instant CLEANUP_NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final Duration SIGNAL_TIMEOUT = Duration.ofSeconds(60);

    private Path root;
    private final List<Child> children = new ArrayList<>();

    @BeforeEach
    void createRoot() throws IOException {
        root = Files.createDirectories(Path.of("build", "test-cross-process-lock", UUID.randomUUID().toString())
                .toAbsolutePath().normalize());
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (Child c : children) {
            c.kill();                                                       // 이 테스트가 만든 자식만
        }
        if (root != null && Files.exists(root)) {
            try (Stream<Path> s = Files.walk(root)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    // ------------------------------------------------------------------ 자식 프로세스

    private final class Child {
        final Process process;
        final Writer stdin;
        final BlockingQueue<String> signals = new LinkedBlockingQueue<>();
        final List<String> other = java.util.Collections.synchronizedList(new ArrayList<>());
        final String name;

        Child() throws Exception {
            String javaBin = ProcessHandle.current().info().command()
                    .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            // 필요한 것만: main 클래스(저장소), 테스트 클래스(진입점), slf4j API (Spring·DB 드라이버 없음)
            String cp = String.join(java.io.File.pathSeparator, location(ImportFileStorage.class),
                    location(UploadLockChildProcess.class), location(org.slf4j.Logger.class));
            ProcessBuilder pb = new ProcessBuilder(javaBin, "-cp", cp, UploadLockChildProcess.class.getName(),
                    root.toString()).redirectErrorStream(true);
            pb.environment().keySet().removeIf(k -> k.startsWith("DB_") || k.startsWith("TEST_DB_")
                    || k.startsWith("SPRING_") || k.startsWith("ANALYTICS_"));
            process = pb.start();
            children.add(this);
            stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(),
                        StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(UploadLockChildProcess.PREFIX)) {
                            signals.add(line.substring(UploadLockChildProcess.PREFIX.length()));
                        } else {
                            other.add(line);
                        }
                    }
                } catch (IOException ignored) {
                    // 프로세스 종료
                }
            }, "upload-lock-child-reader");
            reader.setDaemon(true);
            reader.start();
            String reserved = await("RESERVED ");
            name = reserved.substring("RESERVED ".length());
            assertThat(process.pid()).isNotEqualTo(ProcessHandle.current().pid());
        }

        String await(String prefix) throws InterruptedException {
            long deadline = System.nanoTime() + SIGNAL_TIMEOUT.toNanos();
            while (System.nanoTime() < deadline) {
                String s = signals.poll(250, TimeUnit.MILLISECONDS);
                if (s != null && s.startsWith(prefix)) {
                    return s;
                }
                if (s == null && !process.isAlive() && signals.isEmpty()) {
                    break;
                }
            }
            throw new AssertionError("child did not send " + prefix + " (alive=" + process.isAlive() + ", output="
                    + other + ")");
        }

        void send(String command) throws IOException {
            stdin.write(command + "\n");
            stdin.flush();
        }

        /** 정상 종료: close()까지 끝낸 뒤 프로세스가 끝난다 */
        void release() throws Exception {
            send("RELEASE");
            await("RELEASED");
            send("EXIT");
            assertThat(process.waitFor(SIGNAL_TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        }

        /** 비정상 종료: 정리 없이 OS가 프로세스를 끝낸다 */
        void crash() throws Exception {
            process.destroyForcibly();
            assertThat(process.waitFor(SIGNAL_TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        }

        void kill() throws InterruptedException {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(SIGNAL_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    private static String location(Class<?> c) throws Exception {
        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    // ------------------------------------------------------------------ 부모 쪽 도구

    private ImportFileStorage parentStorage() {
        return new ImportFileStorage(new ImportProperties(root.toString(), Duration.ofMinutes(10), 3, 1000,
                new ImportProperties.Worker(false, Duration.ofSeconds(2))));
    }

    private ImportFileCleaner cleaner(ImportFileStorage s, ImportBatchRepository repo) {
        return new ImportFileCleaner(s, repo, Clock.fixed(CLEANUP_NOW, ZoneOffset.UTC));
    }

    private ImportBatchRepository repo() {
        return new ImportBatchRepository(jdbcTemplate);
    }

    private Path data(String name) {
        return root.resolve(name);
    }

    private Path lockFile(String name) {
        return root.resolve(name + ImportFileStorage.LOCK_SUFFIX);
    }

    private void age(String name, Duration age) throws IOException {
        Files.setLastModifiedTime(data(name), FileTime.from(CLEANUP_NOW.minus(age)));
    }

    private void owner(String file, String status) {
        long u = jdbcTemplate.queryForObject("INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') "
                + "RETURNING id", Long.class, UUID.randomUUID() + "@example.com");
        jdbcTemplate.update("""
                INSERT INTO import_batches (user_id, source_type, original_filename, file_sha256, file_path, status,
                    claim_token, locked_until, completed_at, exchange_rate, period_start, period_end)
                VALUES (?, 'KAGGLE_SAMPLE', 'f.csv', ?, ?, ?, NULL, NULL, NULL, 1345, NULL, NULL)""",
                u, UUID.randomUUID().toString().replace("-", "").repeat(2), file, status);
    }

    /** 다른 프로세스가 잠금을 쥐고 있으면 tryLock()이 예외 없이 null (같은 JVM의 OverlappingFileLockException과 다른 분기) */
    private static Boolean lockHeldElsewhere(Path lock) throws IOException {
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            FileLock l = ch.tryLock();
            if (l == null) {
                return true;
            }
            l.release();
            return false;
        }
    }

    /** OS가 죽은 프로세스의 잠금을 푸는 시점은 즉시가 아닐 수 있다: 제한 시간 안에서 실제 상태를 확인한다 */
    private static void awaitLockReleased(Path lock) throws Exception {
        long deadline = System.nanoTime() + SIGNAL_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!Files.exists(lock) || !lockHeldElsewhere(lock)) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("OS lock was not released");
    }

    // ================================================================== 잠금 보유 중 보호

    @Test
    void aReservationHeldByAnotherProcessProtectsAFiveDayOldOrphanThroughTheRealTryLockNullBranch() throws Exception {
        Child child = new Child();
        String name = child.name;
        age(name, Duration.ofDays(5));                                      // 수정 시각만으로는 고아 기준(1일)을 넘었다
        ImportFileStorage mine = parentStorage();
        assertThat(mine.isReserved(name)).as("parent memory has no reservation").isFalse();
        assertThat(lockHeldElsewhere(lockFile(name))).as("real cross-process tryLock() == null").isTrue();
        // 보호는 잠금 계약 때문이다: 데이터 파일 자체는 열려 있지 않아 읽을 수 있다(Windows 공유 제한으로 막힌 것이 아니다)
        try (FileChannel read = FileChannel.open(data(name), StandardOpenOption.READ)) {
            assertThat(read.size()).isPositive();
        }
        assertThat(mine.holdForCleanup(name)).isEmpty();
        assertThat(cleaner(mine, repo()).purge()).isZero();
        assertThat(Files.exists(data(name))).isTrue();
        assertThat(Files.exists(lockFile(name))).isTrue();

        // 정상 종료(close): 잠금 해제·옆 파일 삭제. DB 소유가 없으면 실제 고아로 정리된다
        child.release();
        assertThat(Files.exists(lockFile(name))).isFalse();
        assertThat(cleaner(mine, repo()).purge()).isOne();
        assertThat(Files.exists(data(name))).isFalse();
    }

    @Test
    void afterANormalReleaseADatabaseOwnedPendingFileIsKeptAndADatabaseErrorDeletesNothing() throws Exception {
        Child child = new Child();
        String name = child.name;
        age(name, Duration.ofDays(5));
        child.release();
        ImportFileStorage mine = parentStorage();
        assertThat(mine.holdForCleanup(name)).isPresent().get().satisfies(ImportFileStorage.CleanupHold::close);

        // DB 오류: 마지막 재조회에서 실패하면 지우지 않는다
        ImportBatchRepository failsOnRecheck = new ImportBatchRepository(jdbcTemplate) {
            private int calls;

            @Override
            public Map<String, List<FileOwner>> findFileOwners(Collection<String> filePaths) {
                if (++calls == 2) {
                    throw new DataAccessResourceFailureException("injected");
                }
                return super.findFileOwners(filePaths);
            }
        };
        assertThatThrownBy(() -> cleaner(mine, failsOnRecheck).purge())
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(Files.exists(data(name))).isTrue();

        // 접수가 커밋된 파일(PENDING)은 경과 시간과 상관없이 남는다
        owner(name, "PENDING");
        assertThat(cleaner(mine, repo()).purge()).isZero();
        assertThat(Files.exists(data(name))).isTrue();
    }

    // ================================================================== 비정상 종료

    @Test
    void aCrashedProcessReleasesItsOsLockAndItsLeftoverDataAndLockFileAreCleanedOnlyWhenOrphaned() throws Exception {
        Child orphan = new Child();
        Child owned = new Child();
        age(orphan.name, Duration.ofDays(5));
        age(owned.name, Duration.ofDays(5));
        owner(owned.name, "PENDING");
        orphan.crash();
        owned.crash();
        awaitLockReleased(lockFile(orphan.name));
        awaitLockReleased(lockFile(owned.name));
        assertThat(Files.exists(lockFile(orphan.name))).as("crash leaves the lock file").isTrue();

        ImportFileStorage mine = parentStorage();
        assertThat(cleaner(mine, repo()).purge()).isOne();
        assertThat(Files.exists(data(orphan.name))).isFalse();
        assertThat(Files.exists(lockFile(orphan.name))).as("removed with its data file").isFalse();
        assertThat(Files.exists(data(owned.name))).as("PENDING owner protects after a crash").isTrue();
        assertThat(Files.exists(lockFile(owned.name))).as("lock file kept with a protected data file").isTrue();
    }

    // ================================================================== 해제와 정리의 경쟁

    @Test
    void cleanupRunningContinuouslyWhileAnotherProcessReleasesNeverDeletesEarlyAndEndsClean() throws Exception {
        Child orphan = new Child();
        Child owned = new Child();
        age(orphan.name, Duration.ofDays(5));
        age(owned.name, Duration.ofDays(5));
        owner(owned.name, "PENDING");
        ImportFileStorage mine = parentStorage();
        ImportFileCleaner c = cleaner(mine, repo());
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger deletedWhileHeld = new AtomicInteger();
        AtomicBoolean released = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread loop = new Thread(() -> {
            try {
                while (!stop.get()) {
                    boolean beforeRelease = !released.get();
                    int n = c.purge();
                    if (beforeRelease && n > 0) {
                        deletedWhileHeld.addAndGet(n);
                    }
                    runs.incrementAndGet();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "cleanup-loop");
        loop.start();
        try {
            for (int i = 0; i < 400 && runs.get() < 20; i++) {
                Thread.sleep(25);
            }
            assertThat(runs.get()).as("cleanup ran while the locks were held").isGreaterThanOrEqualTo(20);
            assertThat(Files.exists(data(orphan.name))).isTrue();
            // 표시를 바꾼 뒤 진행 중이던 정리 한 번이 끝나기를 기다린다: 그 뒤의 정리만 "해제 이후"로 센다 (자식은 아직 잠금을 쥐고 있다)
            released.set(true);
            int inFlight = runs.get();
            while (runs.get() <= inFlight) {
                Thread.sleep(5);
            }
            assertThat(Files.exists(data(orphan.name))).isTrue();
            orphan.release();
            owned.release();
            long deadline = System.nanoTime() + SIGNAL_TIMEOUT.toNanos();
            while (Files.exists(data(orphan.name)) && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            int after = runs.get();
            while (runs.get() < after + 5 && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
        } finally {
            stop.set(true);
            loop.join(SIGNAL_TIMEOUT.toMillis());
        }
        assertThat(failure.get()).isNull();
        assertThat(deletedWhileHeld.get()).isZero();
        assertThat(Files.exists(data(orphan.name))).isFalse();
        assertThat(Files.exists(lockFile(orphan.name))).isFalse();
        assertThat(Files.exists(data(owned.name))).as("PENDING owner kept through the race").isTrue();
        assertThat(Files.exists(lockFile(owned.name))).isFalse();
        assertThat(mine.holdForCleanup(owned.name)).as("no hold leaked").isPresent().get()
                .satisfies(ImportFileStorage.CleanupHold::close);
    }
}
