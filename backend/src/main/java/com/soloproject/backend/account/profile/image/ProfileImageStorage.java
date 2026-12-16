package com.soloproject.backend.account.profile.image;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 프로필 사진 파일 저장소 (PY Y2, SPEC §11.3·§11.6, 설계 §8). DB 트랜잭션 밖에서 쓴다.
 * <ul>
 *   <li>파일 이름은 서버가 만든 소문자 UUID + {@code .jpg}다. 사용자의 원본 파일명은 어디에도 쓰지 않는다.</li>
 *   <li>모든 경로는 이름 형식을 먼저 확인한 뒤 저장 폴더 바로 아래로만 만든다(정규화 후 부모가 저장 폴더가 아니면 거부). 저장 폴더 자체가
 *       링크·junction이거나 실제 경로가 설정 경로와 다르면 쓰기·정리를 하지 않는다. 읽기·삭제는 링크를 따라가지 않은 속성이 일반 파일일 때만 한다.</li>
 *   <li>같은 JVM 예약 목록: 새 파일은 쓰기 전에 이름을 예약하고, 요청이 끝날 때(커밋·롤백 후 자기 정리까지) 예약을 푼다. 고아 정리는 예약된 이름을
 *       건드리지 않는다. <b>예약 목록은 단일 서버 전제다</b>(다른 JVM의 예약은 보이지 않는다). 다중 서버에서의 안전성은 보장하지 않는다.</li>
 *   <li>로그에는 파일 이름·단계·예외 클래스만 남긴다. 사진 바이트·경로·사용자 정보는 남기지 않는다(AGENTS §5).</li>
 * </ul>
 * Windows에서는 확인과 삭제 사이의 교체(TOCTOU)를 완전히 막을 수 없으므로 신뢰된 로컬 저장소만 지원 범위다(CSV 업로드 저장소와 같다).
 */
@Component
public class ProfileImageStorage {

    private static final Logger log = LoggerFactory.getLogger(ProfileImageStorage.class);

    /** 서버가 만드는 이름 형식 (V15 {@code ck_users_profile_image_key}와 같다) */
    public static final Pattern MANAGED_NAME =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg$");

    /** 쓰기 단위. 테스트의 부분 쓰기 실패 주입 지점이 이 단위 사이에 있다 */
    private static final int WRITE_CHUNK = 64 * 1024;

    /** 저장된 파일 (정리용) */
    public record StoredFile(String name, Instant lastModified) {
    }

    /**
     * 정리 대상 목록.
     *
     * @param rootSafe false면 저장 폴더가 링크이거나 실제 경로가 설정 경로와 다르다. 이때는 아무것도 지우지 않는다
     * @param skipped  이름 형식이 다르거나 일반 파일이 아닌(링크·디렉터리·reparse point 등) 항목 수
     */
    public record CleanupView(boolean rootSafe, List<StoredFile> files, int skipped) {
    }

    /** 테스트 전용 장애 주입 지점 (운영에서는 항상 아무 일도 하지 않는다) */
    interface Faults {
        Faults NONE = new Faults() { };

        /** 첫 쓰기 단위를 쓴 뒤 (부분 쓰기 실패 재현) */
        default void afterPartialWrite(String name) throws IOException {
        }

        /** 삭제 직전 (삭제 실패 재현) */
        default void beforeDelete(String name) throws IOException {
        }
    }

    private final Path root;
    private final Set<String> reserved = ConcurrentHashMap.newKeySet();
    private volatile Faults faults = Faults.NONE;

    public ProfileImageStorage(ProfileImageProperties properties) {
        this.root = Path.of(properties.storageDir()).toAbsolutePath().normalize();
    }

    /** 요청 하나가 쥐는 새 파일 이름 예약. 닫으면 예약만 푼다(파일은 지우지 않는다) */
    public final class Reservation implements AutoCloseable {
        private final String name;
        private boolean closed;

        private Reservation(String name) {
            this.name = name;
        }

        public String name() {
            return name;
        }

        /**
         * 예약한 이름으로 새 파일을 쓴다(이미 있으면 실패). 실패하면 일부 쓰인 파일을 바로 지우려 하고, 그것도 실패하면 WARN 로그를 남긴다
         * (남은 파일은 DB가 참조하지 않으므로 고아 정리 대상이다). 호출자는 예외를 500으로 끝낸다.
         */
        public void write(byte[] content) {
            Path p = resolve(name);
            boolean created = false;
            try {
                ensureRoot();
                try (OutputStream out = Files.newOutputStream(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    created = true;
                    for (int off = 0; off < content.length; off += WRITE_CHUNK) {
                        out.write(content, off, Math.min(WRITE_CHUNK, content.length - off));
                        if (off == 0) {
                            faults.afterPartialWrite(name);
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.warn("profile image write failed name={} step=write type={}", name, e.getClass().getSimpleName());
                if (created) {
                    deleteQuietly(name, "write-cleanup");
                }
                throw e instanceof IOException io ? new UncheckedIOException("failed to store profile image", io)
                        : (RuntimeException) e;
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                reserved.remove(name);
            }
        }
    }

    /** 새 이름을 예약한다(파일은 아직 만들지 않는다) */
    public Reservation reserve() {
        String name;
        do {
            name = UUID.randomUUID() + ".jpg";
        } while (!reserved.add(name));
        return new Reservation(name);
    }

    /** 테스트 전용: 지정한 이름을 예약한다(운영 코드는 {@link #reserve()}의 새 UUID만 쓴다) */
    Reservation reserveExactly(String name) {
        resolve(name);
        if (!reserved.add(name)) {
            throw new IllegalStateException("already reserved");
        }
        return new Reservation(name);
    }

    public boolean isReserved(String name) {
        return reserved.contains(name);
    }

    /**
     * 저장된 사진을 읽는다. 일반 파일이 아니거나(링크 등) 없거나 읽지 못하면 {@link IOException}이다.
     */
    public byte[] read(String name) throws IOException {
        Path p = resolve(name);
        BasicFileAttributes a = regularAttributes(p);
        if (a == null) {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new NoSuchFileException(name);
            }
            throw new IOException("not a regular file");
        }
        return Files.readAllBytes(p);
    }

    /** 있으면 지운다. 실패는 WARN 로그만 남기고 false (남은 파일은 고아 정리 대상) */
    public boolean deleteQuietly(String name, String step) {
        try {
            Path p = resolve(name);
            faults.beforeDelete(name);
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.isSymbolicLink() || a.isOther()) {
                log.warn("profile image delete skipped name={} step={} reason=not-regular-file", name, step);
                return false;
            }
            Files.delete(p);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException | RuntimeException e) {
            log.warn("profile image delete failed name={} step={} type={}", name, step, e.getClass().getSimpleName());
            return false;
        }
    }

    // ================================================================== 고아 정리 전용 (설계 §8.3)

    public CleanupView cleanupView() {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return new CleanupView(true, List.of(), 0);
        }
        if (!rootIsReal()) {
            log.warn("profile image cleanup skipped: storage root is not a plain directory path");
            return new CleanupView(false, List.of(), 0);
        }
        List<StoredFile> files = new ArrayList<>();
        int skipped = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                BasicFileAttributes a = regularAttributes(p);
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

    /**
     * 정리 삭제. 지우기 직전에 저장 폴더 실제 경로, 이름 형식, 예약 여부, 일반 파일 여부, 실제 부모 경로, 마지막 수정 시각(목록 때와 같은지)을 다시
     * 확인하고 하나라도 다르면 지우지 않는다.
     *
     * @return 실제로 지웠으면 true
     */
    public boolean deleteForCleanup(String name, Instant expectedLastModified) {
        if (!MANAGED_NAME.matcher(name).matches() || reserved.contains(name) || !rootIsReal()) {
            return false;
        }
        Path p = root.resolve(name);
        try {
            BasicFileAttributes a = regularAttributes(p);
            if (a == null || !a.lastModifiedTime().toInstant().equals(expectedLastModified)
                    || !p.toRealPath(LinkOption.NOFOLLOW_LINKS).getParent().equals(root)) {
                return false;
            }
            faults.beforeDelete(name);
            Files.delete(p);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("profile image delete failed name={} step=cleanup type={}", name, e.getClass().getSimpleName());
            return false;
        }
    }

    // ================================================================== 경로

    /** 저장 폴더 (테스트의 격리 확인용) */
    Path root() {
        return root;
    }

    void setFaults(Faults faults) {
        this.faults = faults == null ? Faults.NONE : faults;
    }

    /** 이름 형식을 확인하고 저장 폴더 바로 아래 경로를 만든다. 형식이 다르거나 폴더 밖이면 거부 */
    Path resolve(String name) {
        if (name == null || !MANAGED_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid profile image name");
        }
        Path p = root.resolve(name).normalize();
        if (!root.equals(p.getParent())) {
            throw new IllegalArgumentException("path outside storage");
        }
        return p;
    }

    /** 폴더를 만들고(없으면) 실제 경로가 설정 경로와 같은 일반 폴더인지 확인한다 */
    private void ensureRoot() throws IOException {
        Files.createDirectories(root);
        if (!rootIsReal()) {
            throw new IOException("storage root is not a plain directory path");
        }
    }

    /** 실제 경로가 설정 경로와 같은가 (모든 상위 경로의 링크를 풀어 비교). 판단할 수 없으면 false */
    private boolean rootIsReal() {
        try {
            return Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && root.toRealPath().equals(root);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 링크를 따라가지 않은 속성이 "일반 파일"일 때만 (링크·디렉터리·기타 reparse point는 null) */
    private static BasicFileAttributes regularAttributes(Path p) {
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() && !a.isSymbolicLink() && !a.isOther() ? a : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
