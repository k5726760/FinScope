package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.IllegalTransactionStateException;

import com.soloproject.backend.outbox.OutboxRepository.ExtendResult;
import com.soloproject.backend.outbox.OutboxRepository.Ownership;

/**
 * {@link OutboxRepository} SQL을 실제 PostgreSQL(테스트 전용 DB)에서 확인한다: 선점·재선점·연장·저장 확인·실패·반납,
 * 만료 경계({@code locked_until > now} 유효), 앱 Clock 시각.
 */
class OutboxRepositoryIntegrationTest extends OutboxTestSupport {

    private static final OutboxEventType CLS = OutboxEventType.ClassificationRequested;
    private static final OutboxEventType ANO = OutboxEventType.AnomalyCheckRequested;

    // ================================================================== Recorder (Q14)

    @Test
    void recorderUsesAppClockAndStillRequiresATransaction() {
        long u = user("rec@example.com");
        clock.set(Instant.parse("2019-10-01T00:00:00.123456789Z"));   // 마이크로초 아래는 버린다
        long id = event(u, CLS);
        assertThat(ts(id, "created_at")).isEqualTo(Instant.parse("2019-10-01T00:00:00.123456Z"));
        assertThat(ts(id, "next_retry_at")).isEqualTo(Instant.parse("2019-10-01T00:00:00.123456Z"));
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isZero();

        assertThatThrownBy(() -> recorder.record(u, "TEST", 1, CLS, Map.of()))
                .isInstanceOf(IllegalTransactionStateException.class);   // MANDATORY 유지
    }

    // ================================================================== 선점

    @Test
    void claimsOnePendingEventWithNewTokenAndLeaseWithoutTouchingRetryCount() {
        long u = user("c1@example.com");
        long first = event(u, CLS);
        long second = event(user("c2@example.com"), CLS);

        ClaimedEvent e = claimed(CLS);

        assertThat(e.id()).isEqualTo(first);   // id 순서, 한 건만
        assertThat(e.reclaimed()).isFalse();
        assertThat(e.retryCount()).isZero();
        Map<String, Object> r = row(first);
        assertThat(r.get("status")).isEqualTo("PROCESSING");
        assertThat(r.get("claim_token")).isEqualTo(e.token());
        assertThat(ts(first, "locked_until")).isEqualTo(T0.plusSeconds(120));
        assertThat(retryCount(first)).isZero();
        assertThat(status(second)).isEqualTo("PENDING");   // 함께 선점하지 않는다
    }

    @Test
    void futureRetryTimeAndUnsupportedTypesAreNotClaimedAndLeftUntouched() {
        long u = user("f@example.com");
        long ano = event(u, ANO);
        long cls = event(user("g@example.com"), CLS);
        jdbcTemplate.update("UPDATE outbox_events SET next_retry_at = ? WHERE id = ?",
                java.sql.Timestamp.from(T0.plusSeconds(1)), cls);
        Map<String, Object> before = row(ano);

        assertThat(claim(CLS)).isInstanceOf(OutboxRepository.Empty.class);   // CLS는 미래, ANO는 미지원
        assertThat(claim()).isInstanceOf(OutboxRepository.Empty.class);      // 처리기가 하나도 없으면 아무것도 선점 안 함
        assertThat(row(ano)).isEqualTo(before);

        clock.set(T0.plusSeconds(1));   // next_retry_at <= now 이면 선점
        assertThat(claimed(CLS).id()).isEqualTo(cls);
    }

    @Test
    void sameUserWithAValidProcessingEventIsSkippedButOtherUsersAreNot() {
        long u = user("same@example.com");
        long a = event(u, CLS);
        long b = event(u, CLS);
        long other = event(user("other@example.com"), CLS);

        assertThat(claimed(CLS).id()).isEqualTo(a);
        assertThat(claimed(CLS).id()).isEqualTo(other);   // b는 같은 사용자 a가 유효한 PROCESSING이라 건너뜀
        assertThat(claim(CLS)).isInstanceOf(OutboxRepository.Empty.class);
        assertThat(status(b)).isEqualTo("PENDING");

        clock.set(T0.plusSeconds(120));   // a 만료(locked_until <= now) → 같은 사용자 b도 선점 가능
        ClaimedEvent next = claimed(CLS);
        assertThat(next.id()).isIn(a, b);
    }

    @Test
    void expiredProcessingIsReclaimedWithIncrementedRetryAndFifthExpiryIsDeadWithoutHandoff() {
        long u = user("lease@example.com");
        long id = event(u, CLS);
        ClaimedEvent first = claimed(CLS);

        clock.set(T0.plusSeconds(119));
        assertThat(claim(CLS)).isInstanceOf(OutboxRepository.Empty.class);   // 아직 유효 (locked_until > now)
        clock.set(T0.plusSeconds(120));                                       // 경계: locked_until == now → 만료
        ClaimedEvent second = claimed(CLS);
        assertThat(second.reclaimed()).isTrue();
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(second.retryCount()).isEqualTo(1);
        assertThat(lastError(id)).isEqualTo("LEASE_EXPIRED");

        Instant t = T0.plusSeconds(120);
        for (int expected = 2; expected <= 4; expected++) {
            t = t.plusSeconds(120);
            clock.set(t);
            assertThat(claimed(CLS).retryCount()).isEqualTo(expected);
        }
        clock.set(t.plusSeconds(120));
        OutboxRepository.ClaimResult r = claim(CLS);
        assertThat(r).isInstanceOf(OutboxRepository.DeadOnReclaim.class);
        assertThat(((OutboxRepository.DeadOnReclaim) r).retryCount()).isEqualTo(5);
        assertThat(status(id)).isEqualTo("DEAD");
        assertThat(retryCount(id)).isEqualTo(5);
        assertThat(lastError(id)).isEqualTo("LEASE_EXPIRED_LIMIT");
        assertThat(row(id).get("claim_token")).isNull();
        assertThat(claim(CLS)).isInstanceOf(OutboxRepository.Empty.class);   // DEAD는 다시 선점되지 않음
    }

    // ================================================================== 연장 (K3)

    @Test
    void extendsWithTokenButRefusesExpiredWrongTokenAndCapsAtFifteenMinutes() {
        long u = user("ext@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);

        clock.set(T0.plusSeconds(60));
        assertThat(extend(e)).isEqualTo(ExtendResult.EXTENDED);
        assertThat(ts(id, "locked_until")).isEqualTo(T0.plusSeconds(180));

        ClaimedEvent forged = new ClaimedEvent(e.id(), e.eventId(), e.userId(), e.aggregateType(), e.aggregateId(),
                e.eventType(), e.payload(), e.retryCount(), false, UUID.randomUUID(), e.claimedAt(), e.lockedUntil(),
                e.createdAt());
        assertThat(extend(forged)).isEqualTo(ExtendResult.LOST);

        // 상한: 최초 선점 + 15분을 넘지 않는다
        Instant t = T0.plusSeconds(60);
        while (t.isBefore(T0.plus(Duration.ofMinutes(14)))) {
            t = t.plusSeconds(100);
            clock.set(t);
            assertThat(extend(e)).isEqualTo(ExtendResult.EXTENDED);
        }
        assertThat(ts(id, "locked_until")).isEqualTo(T0.plus(Duration.ofMinutes(15)));
        // D1: 상한까지 늘어났어도 아직 유효하면 실패가 아니다 (바꾸지 않고 계속, 반복 호출해도 같다)
        clock.set(T0.plus(Duration.ofMinutes(15)).minusSeconds(1));
        assertThat(extend(e)).isEqualTo(ExtendResult.EXTENDED);
        assertThat(extend(e)).isEqualTo(ExtendResult.EXTENDED);
        assertThat(ts(id, "locked_until")).isEqualTo(T0.plus(Duration.ofMinutes(15)));

        clock.set(T0.plus(Duration.ofMinutes(15)));   // 상한 == now: 상한에 닿아 만료
        assertThat(extend(e)).isEqualTo(ExtendResult.CAP_REACHED);
    }

    @Test
    void validLeaseAlreadyAtTheCapIsKeptWithoutShorteningOrFailing() {
        long u = user("cap@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);   // locked_until = T0 + 120초
        clock.set(T0.plusSeconds(119));
        // 상한(선점 + 100초)을 이미 넘어선 유효 선점: 줄이지도 실패하지도 않는다
        assertThat(ext(e, props.lease(), Duration.ofSeconds(100))).isEqualTo(ExtendResult.EXTENDED);
        assertThat(ts(id, "locked_until")).isEqualTo(T0.plusSeconds(120));
    }

    @Test
    void normalExpiryAndCapExpiryAreDistinguished() {
        long u = user("dist@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);
        clock.set(T0.plusSeconds(120));   // 상한(15분) 전, 일반 선점 시간 만료
        assertThat(extend(e)).isEqualTo(ExtendResult.EXPIRED);

        clock.set(T0.plusSeconds(240));
        ClaimedEvent re = claimed(CLS);   // 다시 선점: 새 수명, 이전 토큰은 무효
        assertThat(extend(e)).isEqualTo(ExtendResult.LOST);
        assertThat(retryCount(id)).isEqualTo(1);
        clock.set(re.claimedAt().plusSeconds(100));
        assertThat(extend(re)).isEqualTo(ExtendResult.EXTENDED);
    }

    @Test
    void expiryBoundaryRefusesExtensionAtExactlyLockedUntil() {
        long u = user("edge@example.com");
        event(u, CLS);
        ClaimedEvent e = claimed(CLS);
        clock.set(T0.plusSeconds(120));
        assertThat(extend(e)).isEqualTo(ExtendResult.EXPIRED);
        clock.set(T0.plusSeconds(119).plusNanos(999_999_000));
        assertThat(extend(e)).isEqualTo(ExtendResult.EXTENDED);
    }

    private ExtendResult ext(ClaimedEvent e, Duration lease, Duration cap) {
        ExtendResult r = tx.execute(s -> repository.extend(e, lease, cap));
        return r;
    }

    private Ownership own(ClaimedEvent e) {
        Ownership o = tx.execute(s -> repository.lockForSave(e));
        return o;
    }

    private int publish(ClaimedEvent e) {
        Integer n = tx.execute(s -> repository.publish(e));
        return n == null ? -1 : n;
    }

    private boolean failure(ClaimedEvent e, OutboxFailurePolicy.Fail f) {
        return Boolean.TRUE.equals(tx.execute(s -> repository.recordFailure(e, policy, f)));
    }

    private boolean release(ClaimedEvent e, OutboxFailurePolicy.Release r) {
        return Boolean.TRUE.equals(tx.execute(s -> repository.release(e, r)));
    }

    private ExtendResult extend(ClaimedEvent e) {
        return ext(e, props.lease(), props.leaseCap());
    }

    // ================================================================== 저장 확인·완료

    @Test
    void ownershipUsesTheCurrentClockAfterTheRowLockAndPublishRechecks() {
        long u = user("own@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);

        assertThat(own(e)).isEqualTo(Ownership.VALID);
        clock.set(T0.plusSeconds(120));
        assertThat(own(e)).isEqualTo(Ownership.EXPIRED);
        assertThat(publish(e)).isZero();   // 만료된 토큰으로는 PUBLISHED 안 됨
        assertThat(status(id)).isEqualTo("PROCESSING");

        clock.set(T0.plusSeconds(10));
        assertThat(publish(e)).isEqualTo(1);
        assertThat(status(id)).isEqualTo("PUBLISHED");
        assertThat(ts(id, "published_at")).isEqualTo(T0.plusSeconds(10));
        assertThat(row(id).get("claim_token")).isNull();
        assertThat(own(e)).isEqualTo(Ownership.LOST);
    }

    // ================================================================== 실패·반납

    @Test
    void failureRecordsBackoffAndOnlyWithTheSameToken() {
        long u = user("fail@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);
        OutboxFailurePolicy.Fail timeout = new OutboxFailurePolicy.Fail(OutboxErrorCode.TIMEOUT, "TIMEOUT", Duration.ZERO);

        clock.set(T0.plusSeconds(5));
        assertThat(failure(e, timeout)).isTrue();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(ts(id, "next_retry_at")).isEqualTo(T0.plusSeconds(15));
        assertThat(lastError(id)).isEqualTo("TIMEOUT");
        assertThat(row(id).get("claim_token")).isNull();
        assertThat(row(id).get("locked_until")).isNull();

        // 늦은 실패 기록(이미 반납된 토큰)은 아무것도 바꾸지 않는다
        assertThat(failure(e, timeout)).isFalse();
        assertThat(retryCount(id)).isEqualTo(1);

        // 즉시 DEAD
        clock.set(T0.plusSeconds(15));
        ClaimedEvent again = claimed(CLS);
        OutboxFailurePolicy.Fail invalid = new OutboxFailurePolicy.Fail(OutboxErrorCode.INVALID_REQUEST,
                "INVALID_REQUEST:400", Duration.ZERO);
        assertThat(failure(again, invalid)).isTrue();
        assertThat(status(id)).isEqualTo("DEAD");
        assertThat(retryCount(id)).isEqualTo(2);
        assertThat(lastError(id)).isEqualTo("INVALID_REQUEST:400");
    }

    @Test
    void expiredButNotReclaimedLeaseCanStillRecordItsFailureOnce() {
        long u = user("late@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);
        clock.set(T0.plusSeconds(500));   // 만료됐지만 아무도 다시 선점하지 않음
        OutboxFailurePolicy.Fail f = new OutboxFailurePolicy.Fail(OutboxErrorCode.SERVER_ERROR, "SERVER_ERROR:500",
                Duration.ZERO);
        assertThat(failure(e, f)).isTrue();
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(status(id)).isEqualTo("PENDING");

        // 다시 선점된 뒤 이전 토큰의 실패 기록은 막힌다 (실패 횟수가 두 번 오르지 않음)
        clock.set(T0.plusSeconds(600));
        ClaimedEvent next = claimed(CLS);
        assertThat(next.retryCount()).isEqualTo(1);
        assertThat(failure(e, f)).isFalse();
        assertThat(release(e, new OutboxFailurePolicy.Release("CIRCUIT_OPEN", Duration.ofSeconds(30)))).isFalse();
        assertThat(retryCount(id)).isEqualTo(1);
        assertThat(row(id).get("claim_token")).isEqualTo(next.token());
    }

    @Test
    void releaseKeepsRetryCountAndSchedulesAfterTheCircuitDelay() {
        long u = user("rel@example.com");
        long id = event(u, CLS);
        ClaimedEvent e = claimed(CLS);
        assertThat(release(e, (OutboxFailurePolicy.Release) policy.classify(
                new com.soloproject.backend.analytics.client.AnalyticsException.CircuitOpen("/x", "r", null, null))))
                .isTrue();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(retryCount(id)).isZero();
        assertThat(lastError(id)).isEqualTo("CIRCUIT_OPEN");
        assertThat(ts(id, "next_retry_at")).isEqualTo(T0.plusMillis(31_234));
    }

    @Test
    void repositoryMethodsRequireATransaction() {
        assertThatThrownBy(() -> repository.claim(List.of(CLS), props.lease(), 5))
                .isInstanceOf(IllegalTransactionStateException.class);
    }
}
