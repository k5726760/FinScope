package com.soloproject.backend.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PX X2 계정 토큰 서비스 (SPEC §10.2). 저장소는 모의 객체이고 트랜잭션은 동기화 관리자 표시만 켠다(DB 없음).
 * 실제 DB 동작(부분 UNIQUE·조건부 UPDATE·롤백)은 통합 테스트가 검증한다.
 */
class AccountTokenServiceUnitTest {

    /** 마이크로초 아래 자릿수가 있는 시각: 서비스는 DB 정밀도(마이크로초)로 자른다 */
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00.123456789Z");
    private static final Instant NOW_MICROS = Instant.parse("2026-12-10T03:00:00.123456Z");

    private final AccountTokenRepository repo = mock(AccountTokenRepository.class);
    private final AccountTokenService service =
            new AccountTokenService(repo, new AccountTokenCodec(), Clock.fixed(NOW, ZoneOffset.UTC));

    @AfterEach
    void clearTransactionFlag() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    private static void inTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    @Test
    void everyOperationOutsideATransactionIsRejectedWithoutTouchingTheRepository() {
        assertThatThrownBy(() -> service.issue(1, AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.findCandidateUserId("x", AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.consume(1, "x", AccountTokenPurpose.PASSWORD_RESET))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(repo);
    }

    @Test
    void issueRevokesTheActiveTokenOfTheSamePurposeBeforeInsertingAHashedOne() {
        inTransaction();
        when(repo.insert(anyLong(), any(), anyString(), any(), any())).thenReturn(41L);

        IssuedAccountToken issued = service.issue(5, AccountTokenPurpose.PASSWORD_RESET);

        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(repo);
        order.verify(repo).revokeActive(5, AccountTokenPurpose.PASSWORD_RESET, NOW_MICROS);
        order.verify(repo).insert(eq(5L), eq(AccountTokenPurpose.PASSWORD_RESET), hash.capture(), eq(NOW_MICROS),
                eq(NOW_MICROS.plusSeconds(15 * 60)));
        assertThat(issued.id()).isEqualTo(41);
        assertThat(issued.expiresAt()).isEqualTo(NOW_MICROS.plusSeconds(15 * 60));
        assertThat(issued.rawToken()).hasSize(43);
        // 저장소에는 원문이 아니라 해시만 간다
        assertThat(hash.getValue()).isEqualTo(AccountTokenCodec.hash(issued.rawToken())).isNotEqualTo(issued.rawToken());
    }

    @Test
    void emailVerificationTokensLast24Hours() {
        inTransaction();
        when(repo.insert(anyLong(), any(), anyString(), any(), any())).thenReturn(1L);
        assertThat(service.issue(5, AccountTokenPurpose.EMAIL_VERIFICATION).expiresAt())
                .isEqualTo(NOW_MICROS.plusSeconds(24 * 3600));
    }

    @Test
    void consumeSendsOnlyTheHashTheLockedUserAndThePurpose() {
        inTransaction();
        String raw = new AccountTokenCodec().newRawToken();
        when(repo.consume(AccountTokenCodec.hash(raw), AccountTokenPurpose.EMAIL_VERIFICATION, 9, NOW_MICROS))
                .thenReturn(Optional.of(3L));

        assertThat(service.consume(9, raw, AccountTokenPurpose.EMAIL_VERIFICATION)).contains(3L);
        // 다른 목적·다른 사용자는 저장소 조건이 맞지 않아 빈 값
        assertThat(service.consume(9, raw, AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        assertThat(service.consume(10, raw, AccountTokenPurpose.EMAIL_VERIFICATION)).isEmpty();
    }

    @Test
    void missingOrEmptyRawTokensFailWithoutAQuery() {
        inTransaction();
        assertThat(service.consume(9, null, AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        assertThat(service.consume(9, "", AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        assertThat(service.findCandidateUserId(null, AccountTokenPurpose.PASSWORD_RESET)).isEmpty();
        verifyNoInteractions(repo);
    }

    @Test
    void candidateLookupUsesTheHashAndTheCurrentTime() {
        inTransaction();
        String raw = "forged-or-real";
        when(repo.findActiveUserId(AccountTokenCodec.hash(raw), AccountTokenPurpose.PASSWORD_RESET, NOW_MICROS))
                .thenReturn(Optional.of(12L));
        assertThat(service.findCandidateUserId(raw, AccountTokenPurpose.PASSWORD_RESET)).contains(12L);
    }
}
