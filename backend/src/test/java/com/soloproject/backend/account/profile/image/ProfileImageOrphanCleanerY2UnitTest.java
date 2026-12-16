package com.soloproject.backend.account.profile.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PY Y2, 설계 §8.3): 고아 정리 조건. 가짜 Clock(기준 시각 고정)과 모의 사용자 저장소, {@code build/} 아래 테스트 폴더만 쓴다.
 * 유예(기본 1일)·미래 시각·예약·DB 재확인·이름 형식·삭제 실패·재실행을 각각 확인한다.
 */
class ProfileImageOrphanCleanerY2UnitTest {

    private static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");
    private static final Duration GRACE = Duration.ofDays(1);

    private Path root;
    private ProfileImageStorage storage;
    private UserRepository users;
    private ProfileImageOrphanCleaner cleaner;

    @BeforeEach
    void setUp() {
        root = Path.of("build", "test-profile-images-unit", UUID.randomUUID().toString()).toAbsolutePath().normalize();
        ProfileImageProperties props = new ProfileImageProperties(root.toString(), GRACE, 100);
        storage = new ProfileImageStorage(props);
        users = mock(UserRepository.class);
        cleaner = new ProfileImageOrphanCleaner(storage, users, Clock.fixed(NOW, ZoneId.of("Asia/Seoul")), props);
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (Files.exists(root)) {
            try (Stream<Path> s = Files.walk(root)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private String file(String name, Instant mtime) throws IOException {
        Files.createDirectories(root);
        Path p = Files.write(root.resolve(name), new byte[] {1, 2, 3});
        Files.setLastModifiedTime(p, FileTime.from(mtime));
        return name;
    }

    private String managed(Instant mtime) throws IOException {
        return file(UUID.randomUUID() + ".jpg", mtime);
    }

    private boolean exists(String name) {
        return Files.exists(root.resolve(name));
    }

    @Test
    void anUnreferencedFileOlderThanTheGraceIsDeletedAndARerunDeletesNothing() throws IOException {
        String old = managed(NOW.minus(GRACE));                       // 정확히 유예 경계
        String older = managed(NOW.minus(GRACE).minusSeconds(3600));
        ProfileImageOrphanCleaner.Result r = cleaner.purge(100);
        assertThat(r.deleted()).isEqualTo(2);
        assertThat(exists(old)).isFalse();
        assertThat(exists(older)).isFalse();
        assertThat(cleaner.purge(100).deleted()).isZero();
    }

    @Test
    void filesWithinTheGraceOrWithAFutureTimeAreKeptWithoutAskingTheDatabase() throws IOException {
        String fresh = managed(NOW.minus(GRACE).plusSeconds(1));
        String future = managed(NOW.plus(Duration.ofDays(400)));
        ProfileImageOrphanCleaner.Result r = cleaner.purge(100);
        assertThat(r.deleted()).isZero();
        assertThat(r.kept()).isEqualTo(2);
        assertThat(exists(fresh)).isTrue();
        assertThat(exists(future)).isTrue();
        verify(users, never()).profileImageKeyReferenced(anyString());
    }

    @Test
    void aFileReferencedByTheDatabaseIsKept() throws IOException {
        String referenced = managed(NOW.minus(Duration.ofDays(30)));
        when(users.profileImageKeyReferenced(referenced)).thenReturn(true);
        assertThat(cleaner.purge(100).deleted()).isZero();
        assertThat(exists(referenced)).isTrue();
        verify(users).profileImageKeyReferenced(referenced);
    }

    @Test
    void aReservedFileIsKeptEvenWhenOldAndUnreferenced() throws IOException {
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            file(r.name(), NOW.minus(Duration.ofDays(5)));
            assertThat(cleaner.purge(100).deleted()).isZero();
            assertThat(exists(r.name())).isTrue();
            verify(users, never()).profileImageKeyReferenced(r.name());
        }
    }

    @Test
    void aReservationTakenDuringTheDatabaseCheckStillProtectsTheFile() throws IOException {
        String name = managed(NOW.minus(Duration.ofDays(5)));
        List<ProfileImageStorage.Reservation> taken = new ArrayList<>();
        // 재확인 중에 같은 이름이 예약된 상황(실제로는 UUID라 생기지 않지만 삭제 직전 재확인을 검증한다)
        when(users.profileImageKeyReferenced(name)).thenAnswer(inv -> {
            taken.add(storage.reserveExactly(name));
            return false;
        });
        assertThat(cleaner.purge(100).notDeleted()).isEqualTo(1);
        assertThat(exists(name)).isTrue();
        taken.forEach(ProfileImageStorage.Reservation::close);
    }

    @Test
    void aFileReplacedDuringTheDatabaseCheckIsNotDeleted() throws IOException {
        String name = managed(NOW.minus(Duration.ofDays(5)));
        // 재확인 중에 수정 시각이 바뀌면(다시 쓰임) 목록 때와 달라 지우지 않는다
        when(users.profileImageKeyReferenced(name)).thenAnswer(inv -> {
            Files.setLastModifiedTime(root.resolve(name), FileTime.from(NOW.minus(Duration.ofDays(4))));
            return false;
        });
        assertThat(cleaner.purge(100).notDeleted()).isEqualTo(1);
        assertThat(exists(name)).isTrue();
    }

    @Test
    void namesOutsideTheServerFormatAreNeverTouched() throws IOException {
        Instant old = NOW.minus(Duration.ofDays(30));
        String txt = file("notes.txt", old);
        String upper = file(UUID.randomUUID().toString().toUpperCase() + ".jpg", old);
        String csv = file(UUID.randomUUID() + ".csv", old);
        ProfileImageOrphanCleaner.Result r = cleaner.purge(100);
        assertThat(r.inspected()).isZero();
        assertThat(r.skippedEntries()).isEqualTo(3);
        assertThat(exists(txt)).isTrue();
        assertThat(exists(upper)).isTrue();
        assertThat(exists(csv)).isTrue();
    }

    @Test
    void aDeleteFailureLeavesTheFileForTheNextRun() throws IOException {
        String name = managed(NOW.minus(Duration.ofDays(2)));
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void beforeDelete(String n) throws IOException {
                throw new IOException("locked");
            }
        });
        ProfileImageOrphanCleaner.Result first = cleaner.purge(100);
        assertThat(first.notDeleted()).isEqualTo(1);
        assertThat(exists(name)).isTrue();
        storage.setFaults(null);
        assertThat(cleaner.purge(100).deleted()).isEqualTo(1);
        assertThat(exists(name)).isFalse();
    }

    @Test
    void theInspectionLimitIsRespected() throws IOException {
        for (int i = 0; i < 5; i++) {
            managed(NOW.minus(Duration.ofDays(2)));
        }
        assertThat(cleaner.purge(2).inspected()).isEqualTo(2);
        assertThat(cleaner.purge(100).deleted()).isEqualTo(3);
    }

    @Test
    void oldEnoughBoundary() {
        assertThat(cleaner.oldEnough(NOW.minus(GRACE), NOW)).isTrue();
        assertThat(cleaner.oldEnough(NOW.minus(GRACE).plusMillis(1), NOW)).isFalse();
        assertThat(cleaner.oldEnough(NOW.plusMillis(1), NOW)).isFalse();
    }
}
