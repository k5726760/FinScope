package com.soloproject.backend.account.profile.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 단위 테스트 (PY Y2, 설계 §8.1·§8.3·§8.4): 사진 저장소의 이름·경로 보호, 부분 쓰기 정리, 예약, 정리용 목록·삭제 재확인.
 * 저장 폴더는 {@code build/} 아래 테스트마다 새로 만든 폴더이며 합성 바이트만 쓴다(개발·MANUAL 사진 폴더를 쓰지 않는다).
 */
class ProfileImageStorageY2UnitTest {

    private static final byte[] BYTES = new byte[200_000];

    private Path root;
    private ProfileImageStorage storage;

    @BeforeEach
    void setUp() {
        root = Path.of("build", "test-profile-images-unit", UUID.randomUUID().toString()).toAbsolutePath().normalize();
        storage = new ProfileImageStorage(new ProfileImageProperties(root.toString(), Duration.ofDays(1), 100));
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (Files.exists(root)) {
            try (Stream<Path> s = Files.walk(root)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static String uuidName() {
        return UUID.randomUUID() + ".jpg";
    }

    @Test
    void storageRootIsUnderBuild() {
        assertThat(storage.root()).isEqualTo(root);
        assertThat(root.toString().replace('\\', '/')).contains("/backend/build/test-profile-images-unit/");
    }

    @Test
    void reservedNamesAreServerUuidsWrittenOnceAndReleasedOnClose() throws IOException {
        String name;
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            name = r.name();
            assertThat(name).matches(ProfileImageStorage.MANAGED_NAME);
            assertThat(storage.isReserved(name)).isTrue();
            r.write(BYTES);
            assertThat(storage.read(name)).isEqualTo(BYTES);
            assertThatThrownBy(() -> r.write(BYTES)).isInstanceOf(UncheckedIOException.class);   // 같은 이름 덮어쓰기 없음
            assertThat(storage.read(name)).isEqualTo(BYTES);
        }
        assertThat(storage.isReserved(name)).isFalse();
        assertThat(Files.exists(root.resolve(name))).isTrue();   // 예약 해제는 파일을 지우지 않는다
    }

    @Test
    void namesOutsideTheServerFormatOrOutsideTheFolderAreRejected() {
        for (String bad : new String[] {"../x.jpg", "..\\x.jpg", "x.jpg", uuidName().toUpperCase(), uuidName().replace(".jpg", ".png"),
                "sub/" + uuidName(), root.resolve(uuidName()).toString(), "", " " + uuidName(), uuidName() + "/.."}) {
            assertThatThrownBy(() -> storage.resolve(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storage.read(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThat(storage.deleteQuietly(bad, "test")).as(bad).isFalse();
            assertThat(storage.deleteForCleanup(bad, Instant.EPOCH)).as(bad).isFalse();
        }
        assertThatThrownBy(() -> storage.resolve(null)).isInstanceOf(IllegalArgumentException.class);
        String ok = uuidName();
        assertThat(storage.resolve(ok)).isEqualTo(root.resolve(ok));
    }

    @Test
    void aFailedWriteRemovesThePartialFile() {
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void afterPartialWrite(String name) throws IOException {
                throw new IOException("disk full");
            }
        });
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            assertThatThrownBy(() -> r.write(BYTES)).isInstanceOf(UncheckedIOException.class);
            assertThat(Files.exists(root.resolve(r.name()))).isFalse();
        }
    }

    @Test
    void whenThePartialFileCannotBeDeletedItStaysAsAnOrphan() {
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void afterPartialWrite(String name) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public void beforeDelete(String name) throws IOException {
                throw new IOException("locked");
            }
        });
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            assertThatThrownBy(() -> r.write(BYTES)).isInstanceOf(UncheckedIOException.class);
            assertThat(Files.exists(root.resolve(r.name()))).isTrue();   // 고아 정리 대상으로 남는다
        }
    }

    @Test
    void readingAMissingFileOrADirectoryFails() throws IOException {
        String missing = uuidName();
        assertThatThrownBy(() -> storage.read(missing)).isInstanceOf(NoSuchFileException.class);
        String dir = uuidName();
        Files.createDirectories(root.resolve(dir));
        assertThatThrownBy(() -> storage.read(dir)).isInstanceOf(IOException.class);
        assertThat(storage.deleteQuietly(dir, "test")).isFalse();
        assertThat(Files.isDirectory(root.resolve(dir))).isTrue();
    }

    @Test
    void deleteQuietlyReportsFailureWithoutThrowing() throws IOException {
        String name;
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            name = r.name();
            r.write(BYTES);
        }
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void beforeDelete(String n) throws IOException {
                throw new IOException("locked");
            }
        });
        assertThat(storage.deleteQuietly(name, "test")).isFalse();
        assertThat(Files.exists(root.resolve(name))).isTrue();
        storage.setFaults(null);
        assertThat(storage.deleteQuietly(name, "test")).isTrue();
        assertThat(storage.deleteQuietly(name, "test")).isFalse();   // 이미 없음
    }

    @Test
    void cleanupViewListsOnlyRegularFilesWithTheServerNameFormat() throws IOException {
        assertThat(storage.cleanupView().files()).isEmpty();   // 폴더가 아직 없음
        Files.createDirectories(root);
        String good = uuidName();
        Files.write(root.resolve(good), BYTES);
        Files.write(root.resolve("notes.txt"), BYTES);
        Files.write(root.resolve(UUID.randomUUID() + ".csv"), BYTES);
        Files.write(root.resolve(UUID.randomUUID().toString().toUpperCase() + ".jpg"), BYTES);
        Files.createDirectories(root.resolve(uuidName()));   // 이름은 맞지만 폴더
        ProfileImageStorage.CleanupView view = storage.cleanupView();
        assertThat(view.rootSafe()).isTrue();
        assertThat(view.files()).extracting(ProfileImageStorage.StoredFile::name).containsExactly(good);
        assertThat(view.skipped()).isEqualTo(4);
    }

    @Test
    void cleanupDeleteRechecksReservationAndModificationTime() throws IOException {
        String name;
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            name = r.name();
            r.write(BYTES);
            Instant mtime = Files.getLastModifiedTime(root.resolve(name)).toInstant();
            assertThat(storage.deleteForCleanup(name, mtime)).isFalse();   // 예약 중
        }
        Path p = root.resolve(name);
        Files.setLastModifiedTime(p, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        assertThat(storage.deleteForCleanup(name, Instant.parse("2026-01-02T00:00:00Z"))).isFalse();   // 목록 뒤 바뀜
        assertThat(Files.exists(p)).isTrue();
        assertThat(storage.deleteForCleanup(name, Instant.parse("2026-01-01T00:00:00Z"))).isTrue();
        assertThat(Files.exists(p)).isFalse();
    }

    @Test
    void symbolicLinksAreSkippedAndALinkedRootIsUnsafe() throws IOException {
        Files.createDirectories(root);
        Path outside = Files.createDirectories(root.getParent().resolve(UUID.randomUUID() + "-outside"));
        try {
            Path target = Files.write(outside.resolve("victim.bin"), BYTES);
            String linkName = uuidName();
            try {
                Files.createSymbolicLink(root.resolve(linkName), target);
            } catch (UnsupportedOperationException | IOException | SecurityException e) {
                assumeTrue(false, "symbolic links are not available here");
            }
            ProfileImageStorage.CleanupView view = storage.cleanupView();
            assertThat(view.files()).isEmpty();
            assertThat(view.skipped()).isEqualTo(1);
            assertThatThrownBy(() -> storage.read(linkName)).isInstanceOf(IOException.class);   // 링크를 따라 읽지 않는다
            assertThat(storage.deleteQuietly(linkName, "test")).isFalse();
            assertThat(Files.exists(target)).isTrue();

            Path linkedRoot = root.getParent().resolve(UUID.randomUUID() + "-linked-root");
            Files.createSymbolicLink(linkedRoot, outside);
            ProfileImageStorage linked = new ProfileImageStorage(new ProfileImageProperties(linkedRoot.toString(), Duration.ofDays(1), 100));
            assertThat(linked.cleanupView().rootSafe()).isFalse();
            try (ProfileImageStorage.Reservation r = linked.reserve()) {
                assertThatThrownBy(() -> r.write(BYTES)).isInstanceOf(UncheckedIOException.class);   // 링크 폴더에는 쓰지 않는다
            }
            Files.delete(linkedRoot);
        } finally {
            try (Stream<Path> s = Files.walk(outside)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void graceBelowOneHourIsRejected() {
        assertThatThrownBy(() -> new ProfileImageProperties("x", Duration.ofMinutes(59), 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ProfileImageProperties("x", Duration.ofHours(1), 1).orphanGrace()).isEqualTo(Duration.ofHours(1));
        assertThatThrownBy(() -> new ProfileImageProperties(" ", Duration.ofDays(1), 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProfileImageProperties("x", Duration.ofDays(1), 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
