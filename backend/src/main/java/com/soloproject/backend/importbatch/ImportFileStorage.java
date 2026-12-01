package com.soloproject.backend.importbatch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 업로드 파일 저장소 (SPEC §2.5 ①-2). DB 트랜잭션 밖에서 쓴다.
 * <ul>
 *   <li>파일 이름은 {@code {UUID}.csv}로 서버가 정한다. 사용자의 원본 파일명은 경로에 쓰지 않는다(경로 조작 방지).</li>
 *   <li>DB에는 저장 폴더 기준 파일 이름만 기록한다. 이름이 저장 폴더 밖을 가리키면 거부한다.</li>
 *   <li>저장 폴더는 Git 제외 대상이다({@code .gitignore}의 {@code storage/}, 테스트는 {@code build/}).</li>
 * </ul>
 */
@Component
public class ImportFileStorage {

    private static final Logger log = LoggerFactory.getLogger(ImportFileStorage.class);

    /** 저장된 파일 (정리 배치용) */
    public record StoredFile(String name, Instant lastModified) {
    }

    private final Path root;

    public ImportFileStorage(ImportProperties properties) {
        this.root = Path.of(properties.storageDir()).toAbsolutePath().normalize();
    }

    /** 새 파일로 저장하고 file_path 값(파일 이름)을 돌려준다 */
    public String write(byte[] content) {
        String name = UUID.randomUUID() + ".csv";
        try {
            Files.createDirectories(root);
            Files.write(resolve(name), content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to store upload", e);
        }
        return name;
    }

    public byte[] read(String name) throws IOException {
        return Files.readAllBytes(resolve(name));
    }

    public boolean exists(String name) {
        return Files.exists(resolve(name));
    }

    /** 없으면 아무 일도 하지 않는다. 실패는 기록만 한다(정리 배치가 다시 지운다). */
    public boolean deleteQuietly(String name) {
        try {
            return Files.deleteIfExists(resolve(name));
        } catch (IOException | RuntimeException e) {
            log.warn("failed to delete stored upload name={} type={}", name, e.getClass().getSimpleName());
            return false;
        }
    }

    public List<StoredFile> list() {
        List<StoredFile> files = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root, "*.csv")) {
            for (Path p : stream) {
                files.add(new StoredFile(p.getFileName().toString(), Files.getLastModifiedTime(p).toInstant()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    // ================================================================== 정리 전용 (P5 5-8 M10)
    // 기존 write·read·exists·deleteQuietly·list·resolve 동작은 그대로다. 정리 배치만 아래의 더 엄격한 검사를 쓴다.

    /** 서버가 만드는 이름 형식 ({@link #write}: 소문자 UUID + .csv) */
    static final java.util.regex.Pattern MANAGED_NAME =
            java.util.regex.Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.csv$");

    /**
     * 정리 대상 목록.
     *
     * @param rootSafe false면 저장 폴더가 없거나 실제 경로가 설정 경로와 다르다(폴더나 상위 경로가 링크·junction 등).
     *                 이때는 아무것도 지우지 않는다
     * @param skipped  이름 형식이 다르거나 일반 파일이 아닌(링크·디렉터리·reparse point 등) 항목 수
     */
    public record CleanupView(boolean rootSafe, List<StoredFile> files, int skipped) {
    }

    /** 실제 경로가 설정 경로와 같은가 (모든 상위 경로의 링크를 풀어 비교). 판단할 수 없으면 false */
    private boolean rootIsReal() {
        try {
            return Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS) && root.toRealPath().equals(root);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    public CleanupView cleanupView() {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return new CleanupView(true, List.of(), 0);
        }
        if (!rootIsReal()) {
            log.warn("upload cleanup skipped: storage root is not a plain directory path");
            return new CleanupView(false, List.of(), 0);
        }
        List<StoredFile> files = new ArrayList<>();
        int skipped = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                java.nio.file.attribute.BasicFileAttributes a = regularAttributes(p);
                if (!MANAGED_NAME.matcher(name).matches() || a == null) {
                    skipped++;
                    continue;
                }
                files.add(new StoredFile(name, a.lastModifiedTime().toInstant()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new CleanupView(true, files, skipped);
    }

    /** 링크를 따라가지 않은 속성이 "일반 파일"일 때만 (링크·디렉터리·기타 reparse point는 null) */
    private static java.nio.file.attribute.BasicFileAttributes regularAttributes(Path p) {
        try {
            java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(p,
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() && !a.isSymbolicLink() && !a.isOther() ? a : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * 정리 배치 삭제. 지우기 직전에 저장 폴더 실제 경로, 이름 형식, 일반 파일 여부, 실제 부모 경로, 마지막 수정 시각(목록 때와 같은지)을
     * 다시 확인하고 하나라도 다르면 지우지 않는다. Windows에서는 확인과 삭제 사이의 교체(TOCTOU)를 완전히 막을 수 없다
     * (안전한 상대 경로 삭제 API가 없다). 그래서 신뢰된 로컬 저장소만 지원 범위로 둔다.
     *
     * @return 실제로 지웠으면 true
     */
    public boolean deleteForCleanup(String name, Instant expectedLastModified) {
        if (!MANAGED_NAME.matcher(name).matches() || !rootIsReal()) {
            return false;
        }
        Path p = root.resolve(name);
        try {
            java.nio.file.attribute.BasicFileAttributes a = regularAttributes(p);
            if (a == null || !a.lastModifiedTime().toInstant().equals(expectedLastModified)
                    || !p.toRealPath(java.nio.file.LinkOption.NOFOLLOW_LINKS).getParent().equals(root)) {
                return false;
            }
            Files.delete(p);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("failed to delete stored upload name={} type={}", name, e.getClass().getSimpleName());
            return false;
        }
    }

    // ================================================================== 접수 중 파일 보호 (P5 5-8 보완 A)
    // 업로드 요청은 파일을 만들기 전에 이름을 예약하고, 접수 트랜잭션이 끝날 때까지(커밋·롤백 후 자기 정리까지) 예약을 쥔다.
    // 정리 배치는 예약된 파일을 경과 시간·DB 상태와 상관없이 건드리지 않는다. 보호 수단은 둘이다.
    //  1) 같은 JVM: 메모리 예약 목록. 정리 배치는 이 목록을 먼저 보고, 예약된 이름이면 파일을 열지도 않는다
    //     (POSIX에서는 같은 프로세스의 다른 채널을 닫으면 그 파일의 OS 잠금이 모두 풀리기 때문이다).
    //  2) 다른 JVM(같은 저장 폴더를 쓰는 신뢰된 로컬 인스턴스): 옆 파일 {name}.lock 의 OS 배타 잠금.
    //     데이터 파일 자체를 잠그지 않는 이유는 Windows 바이트 범위 잠금이 워커의 읽기까지 막기 때문이다.
    // 예약은 데이터 파일보다 먼저 생기고(잠금 → 파일 생성) 데이터 파일 처리가 끝난 뒤 풀린다. 그래서 정리 배치가 예약이 없음을
    // 확인한 시점에는 그 파일의 접수는 끝났고 DB 상태가 최종이다(이름은 UUID라 다시 쓰이지 않는다).

    static final String LOCK_SUFFIX = ".lock";

    private final java.util.Set<String> reserved = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 접수 중 예약. 닫으면 잠금을 풀고 옆 파일을 지운 뒤 예약 목록에서 뺀다. 데이터 파일은 지우지 않는다 */
    public final class Reservation implements AutoCloseable {
        private final String name;
        private final java.nio.channels.FileChannel lockChannel;
        private final java.nio.channels.FileLock lock;
        private boolean closed;

        private Reservation(String name, java.nio.channels.FileChannel lockChannel, java.nio.channels.FileLock lock) {
            this.name = name;
            this.lockChannel = lockChannel;
            this.lock = lock;
        }

        public String name() {
            return name;
        }

        /** 예약한 이름의 데이터 파일에 내용을 쓴다 (예약 때 빈 파일로 만들어져 있다) */
        public void write(byte[] content) {
            try {
                Files.write(resolve(name), content, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                throw new UncheckedIOException("failed to store upload", e);
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                lock.release();
            } catch (IOException | RuntimeException e) {
                log.warn("failed to release upload reservation lock type={}", e.getClass().getSimpleName());
            }
            try {
                lockChannel.close();
            } catch (IOException | RuntimeException e) {
                log.warn("failed to close upload reservation lock type={}", e.getClass().getSimpleName());
            }
            try {
                Files.deleteIfExists(root.resolve(name + LOCK_SUFFIX));
            } catch (IOException | RuntimeException e) {
                log.warn("failed to delete upload reservation lock file type={}", e.getClass().getSimpleName());
            }
            reserved.remove(name);   // 마지막: 예약이 없으면 잠금·데이터 파일 처리가 모두 끝난 상태다
        }
    }

    /**
     * 새 이름을 예약하고 빈 데이터 파일을 만든다 (예약 → 옆 파일 잠금 → 데이터 파일 생성 순서).
     * 호출자는 접수가 끝나고 필요한 파일 정리까지 마친 뒤 닫는다.
     */
    public Reservation reserve() {
        String name = UUID.randomUUID() + ".csv";
        reserved.add(name);
        java.nio.channels.FileChannel ch = null;
        java.nio.channels.FileLock lock = null;
        try {
            Files.createDirectories(root);
            ch = java.nio.channels.FileChannel.open(resolveLock(name), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
            lock = ch.lock();
            Files.write(resolve(name), new byte[0], StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return new Reservation(name, ch, lock);
        } catch (IOException | RuntimeException e) {
            try {
                if (lock != null) {
                    lock.release();
                }
                if (ch != null) {
                    ch.close();
                }
                Files.deleteIfExists(root.resolve(name + LOCK_SUFFIX));
                Files.deleteIfExists(resolve(name));
            } catch (IOException | RuntimeException cleanup) {
                log.warn("failed to undo upload reservation type={}", cleanup.getClass().getSimpleName());
            }
            reserved.remove(name);
            throw e instanceof IOException io ? new UncheckedIOException("failed to store upload", io)
                    : (RuntimeException) e;
        }
    }

    /** 정리 배치 보유권: 지우는 동안 다른 인스턴스의 예약과 겹치지 않음을 보장한다 */
    public interface CleanupHold extends AutoCloseable {
        @Override
        void close();
    }

    private static final CleanupHold NO_LOCK_FILE = () -> { };

    /**
     * 정리 배치가 이 파일을 다뤄도 되는가. 같은 JVM에서 예약 중이거나, 옆 잠금 파일을 다른 쪽이 잠그고 있거나, 판단할 수 없으면
     * 비어 있다(지우지 않는다). 옆 파일이 없으면 접수가 끝났거나 예약 기능 이전에 만들어진 파일이다.
     * 돌려받은 보유권을 쥔 채로 DB 재조회와 {@link #deleteForCleanup}을 하고 닫는다.
     */
    public java.util.Optional<CleanupHold> holdForCleanup(String name) {
        if (!MANAGED_NAME.matcher(name).matches() || reserved.contains(name)) {
            return java.util.Optional.empty();
        }
        Path lockFile = root.resolve(name + LOCK_SUFFIX);
        java.nio.channels.FileChannel ch;
        try {
            ch = java.nio.channels.FileChannel.open(lockFile, StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.NoSuchFileException e) {
            return java.util.Optional.of(NO_LOCK_FILE);
        } catch (IOException | RuntimeException e) {
            return java.util.Optional.empty();
        }
        try {
            java.nio.channels.FileLock lock = ch.tryLock();
            if (lock == null) {
                ch.close();
                return java.util.Optional.empty();   // 다른 인스턴스가 접수 중
            }
            return java.util.Optional.of(() -> {
                try {
                    lock.release();
                    ch.close();
                } catch (IOException | RuntimeException e) {
                    log.warn("failed to release cleanup hold type={}", e.getClass().getSimpleName());
                }
            });
        } catch (IOException | RuntimeException e) {   // 같은 JVM의 다른 채널이 쥐면 OverlappingFileLockException
            try {
                ch.close();
            } catch (IOException ignored) {
                // 닫기 실패는 판단에 영향이 없다
            }
            return java.util.Optional.empty();
        }
    }

    /** 데이터 파일을 지운 뒤 남은 옆 잠금 파일(접수 중 종료된 경우)을 지운다. 보유권을 쥔 채로 부른다 */
    public void deleteLockFileQuietly(String name) {
        if (!MANAGED_NAME.matcher(name).matches()) {
            return;
        }
        try {
            Path lockFile = root.resolve(name + LOCK_SUFFIX);
            java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(lockFile,
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (a.isRegularFile() && !a.isSymbolicLink() && !a.isOther()) {
                Files.delete(lockFile);
            }
        } catch (java.nio.file.NoSuchFileException e) {
            // 없으면 할 일이 없다
        } catch (IOException | RuntimeException e) {
            log.warn("failed to delete stale reservation lock file type={}", e.getClass().getSimpleName());
        }
    }

    boolean isReserved(String name) {
        return reserved.contains(name);
    }

    private Path resolveLock(String name) {
        Path p = root.resolve(name + LOCK_SUFFIX).normalize();
        if (!p.getParent().equals(root)) {
            throw new IllegalArgumentException("path outside storage");
        }
        return p;
    }

    /** 테스트·정리 배치용: 실제 경로 */
    Path resolve(String name) {
        Path p = root.resolve(name).normalize();
        if (!p.getParent().equals(root)) {
            throw new IllegalArgumentException("path outside storage");
        }
        return p;
    }
}
