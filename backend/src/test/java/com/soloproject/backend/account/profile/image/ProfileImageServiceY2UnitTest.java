package com.soloproject.backend.account.profile.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.soloproject.backend.auth.dto.MeResponse;
import com.soloproject.backend.global.db.AccountLockTimeout;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.user.UserRepository;

/**
 * 단위 테스트 (PY Y2, 설계 §8.2): 파일·트랜잭션 순서. 트랜잭션 쪽은 모의 객체이고 파일은 {@code build/} 아래 테스트 폴더의 실제 파일이다.
 * <ul>
 *   <li>확실한 롤백(동기화 완료 상태 ROLLED_BACK 또는 등록 전 실패) → 새 파일 즉시 삭제, 원래 예외 그대로</li>
 *   <li>커밋 결과 불확실(완료 상태 UNKNOWN) → 새 파일을 지우지 않고 500</li>
 *   <li>커밋 성공 → 이전 파일 삭제, 삭제 실패는 응답에 영향 없음</li>
 *   <li>새 파일 쓰기 실패 → 트랜잭션을 시작하지 않음</li>
 * </ul>
 */
class ProfileImageServiceY2UnitTest {

    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3};

    private Path root;
    private ProfileImageStorage storage;
    private ProfileImageWriter writer;
    private ProfileImageService service;
    private final List<String> newKeys = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        root = Path.of("build", "test-profile-images-unit", UUID.randomUUID().toString()).toAbsolutePath().normalize();
        storage = new ProfileImageStorage(new ProfileImageProperties(root.toString(), Duration.ofDays(1), 100));
        writer = mock(ProfileImageWriter.class);
        AccountLockTimeout lockTimeout = mock(AccountLockTimeout.class);
        when(lockTimeout.run(anyString(), any())).thenAnswer(inv -> ((Supplier<Object>) inv.getArgument(1)).get());
        service = new ProfileImageService(mock(UserRepository.class), storage, writer, lockTimeout);
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        if (Files.exists(root)) {
            try (Stream<Path> s = Files.walk(root)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static MeResponse me(long version) {
        return new MeResponse(1L, "a@example.com", OffsetDateTime.parse("2026-12-16T12:00:00+09:00"), "ROLE_USER", true, null,
                true, OffsetDateTime.parse("2026-12-16T12:00:00+09:00"), version);
    }

    /** 실제 트랜잭션 동기화처럼 완료 상태를 기록하게 한다 */
    private static void complete(ProfileImageWriter.Completion completion, int status) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            completion.register();
            for (TransactionSynchronization s : TransactionSynchronizationManager.getSynchronizations()) {
                s.afterCompletion(status);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private String existing() throws IOException {
        try (ProfileImageStorage.Reservation r = storage.reserve()) {
            r.write(JPEG);
            return r.name();
        }
    }

    private List<String> filesOnDisk() throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(root)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void successDeletesThePreviousFileOnlyAfterTheTransaction() throws IOException {
        String old = existing();
        when(writer.replace(eq(1L), eq(3L), anyString(), any())).thenAnswer(inv -> {
            newKeys.add(inv.getArgument(2));
            assertThat(Files.exists(root.resolve(old))).as("커밋 전에는 이전 파일이 남아 있다").isTrue();
            assertThat(Files.exists(root.resolve((String) inv.getArgument(2)))).as("새 파일은 트랜잭션 전에 쓴다").isTrue();
            complete(inv.getArgument(3), TransactionSynchronization.STATUS_COMMITTED);
            return new ProfileImageWriter.Result(me(4), old);
        });
        assertThat(service.replace(1L, 3L, JPEG).profileVersion()).isEqualTo(4);
        assertThat(filesOnDisk()).containsExactly(newKeys.get(0));
        assertThat(storage.isReserved(newKeys.get(0))).isFalse();
    }

    @Test
    void aFailedPreviousFileDeleteDoesNotChangeTheResponse() throws IOException {
        String old = existing();
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void beforeDelete(String name) throws IOException {
                if (name.equals(old)) {
                    throw new IOException("locked");
                }
            }
        });
        when(writer.replace(eq(1L), eq(0L), anyString(), any())).thenAnswer(inv -> {
            newKeys.add(inv.getArgument(2));
            return new ProfileImageWriter.Result(me(1), old);
        });
        assertThat(service.replace(1L, 0L, JPEG).profileVersion()).isEqualTo(1);
        assertThat(filesOnDisk()).containsExactlyInAnyOrder(old, newKeys.get(0));   // 이전 파일은 고아로 남는다
    }

    @Test
    void aRolledBackTransactionDeletesTheNewFileAndKeepsTheOldOne() throws IOException {
        String old = existing();
        when(writer.replace(anyLong(), anyLong(), anyString(), any())).thenAnswer(inv -> {
            newKeys.add(inv.getArgument(2));
            complete(inv.getArgument(3), TransactionSynchronization.STATUS_ROLLED_BACK);
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        });
        assertThatThrownBy(() -> service.replace(1L, 0L, JPEG)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).errorCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);
        assertThat(filesOnDisk()).containsExactly(old);
        assertThat(storage.isReserved(newKeys.get(0))).isFalse();
    }

    @Test
    void aFailureBeforeTheTransactionStartedIsTreatedAsRolledBack() throws IOException {
        when(writer.replace(anyLong(), anyLong(), anyString(), any())).thenAnswer(inv -> {
            newKeys.add(inv.getArgument(2));
            throw new ApiException(ErrorCode.RESOURCE_BUSY);   // 동기화 등록 전 실패
        });
        assertThatThrownBy(() -> service.replace(1L, 0L, JPEG)).isInstanceOf(ApiException.class);
        assertThat(filesOnDisk()).isEmpty();
    }

    @Test
    void anUncertainCommitKeepsTheNewFileAndAnswers500() throws IOException {
        String old = existing();
        when(writer.replace(anyLong(), anyLong(), anyString(), any())).thenAnswer(inv -> {
            newKeys.add(inv.getArgument(2));
            complete(inv.getArgument(3), TransactionSynchronization.STATUS_UNKNOWN);
            throw new TransactionSystemException("commit failed");
        });
        assertThatThrownBy(() -> service.replace(1L, 0L, JPEG)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).errorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(filesOnDisk()).containsExactlyInAnyOrder(old, newKeys.get(0));   // 둘 다 지우지 않는다
        assertThat(storage.isReserved(newKeys.get(0))).isFalse();
    }

    @Test
    void aWriteFailureNeverStartsTheTransaction() {
        storage.setFaults(new ProfileImageStorage.Faults() {
            @Override
            public void afterPartialWrite(String name) throws IOException {
                throw new IOException("disk full");
            }
        });
        assertThatThrownBy(() -> service.replace(1L, 0L, new byte[100_000])).isInstanceOf(RuntimeException.class);
        verify(writer, never()).replace(anyLong(), anyLong(), anyString(), any());
    }

    @Test
    void removeDeletesThePreviousFileAfterCommitAndANoOpDeletesNothing() throws IOException {
        String old = existing();
        when(writer.remove(eq(1L), eq(2L), any())).thenReturn(new ProfileImageWriter.Result(me(3), old));
        when(writer.remove(eq(1L), eq(3L), any())).thenReturn(new ProfileImageWriter.Result(me(3), null));
        assertThat(service.remove(1L, 2L).profileVersion()).isEqualTo(3);
        assertThat(filesOnDisk()).isEmpty();
        assertThat(service.remove(1L, 3L).profileVersion()).isEqualTo(3);
    }

    @Test
    void commitUncertaintyIsDecidedOnlyByTheCompletionStatus() {
        ProfileImageWriter.Completion none = new ProfileImageWriter.Completion();
        assertThat(ProfileImageService.commitUncertain(none)).isFalse();
        for (int status : new int[] {TransactionSynchronization.STATUS_ROLLED_BACK, TransactionSynchronization.STATUS_UNKNOWN,
                TransactionSynchronization.STATUS_COMMITTED}) {
            ProfileImageWriter.Completion c = new ProfileImageWriter.Completion();
            complete(c, status);
            assertThat(ProfileImageService.commitUncertain(c)).as("status %d", status)
                    .isEqualTo(status != TransactionSynchronization.STATUS_ROLLED_BACK);
        }
    }
}
