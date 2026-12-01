package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;

import com.soloproject.backend.analytics.client.AnalyticsException;
import com.soloproject.backend.analytics.client.AnalyticsFailureKind;

/** {@link OutboxFailurePolicy} 단위 테스트 (DB·Spring 없음). 지터는 고정 함수로 결정적으로 검증한다. */
class OutboxFailurePolicyUnitTest {

    private static final OutboxProperties P = OutboxProperties.defaults();
    private static final OutboxFailurePolicy POLICY = new OutboxFailurePolicy(P, () -> 1234);
    private static final String EP = "/internal/v1/classifications";

    private static OutboxFailurePolicy.Fail fail(Throwable t) {
        return (OutboxFailurePolicy.Fail) POLICY.classify(t);
    }

    private static AnalyticsException.Unavailable unavailable(AnalyticsFailureKind kind, Integer status) {
        return new AnalyticsException.Unavailable(kind, EP, "r1", status, null);
    }

    // ================================================================== 백오프·지터

    @Test
    void backoffDoublesFromTenSecondsAndCapsAtSixHundred() {
        assertThat(List.of(1, 2, 3, 4, 5, 6, 7, 8, 30).stream().map(POLICY::backoff).toList()).containsExactly(
                Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofSeconds(80),
                Duration.ofSeconds(160), Duration.ofSeconds(320), Duration.ofSeconds(600), Duration.ofSeconds(600),
                Duration.ofSeconds(600));
        assertThatThrownBy(() -> POLICY.backoff(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fourFailuresGoBackToPendingAndTheFifthIsDead() {
        OutboxFailurePolicy.Fail f = fail(unavailable(AnalyticsFailureKind.TIMEOUT, null));
        int[] expectedDelay = {10, 20, 40, 80};
        for (int before = 0; before < 4; before++) {
            OutboxFailurePolicy.Next n = POLICY.next(f, before);
            assertThat(n.retryCount()).isEqualTo(before + 1);
            assertThat(n.dead()).isFalse();
            assertThat(n.delay()).isEqualTo(Duration.ofSeconds(expectedDelay[before]));
        }
        OutboxFailurePolicy.Next fifth = POLICY.next(f, 4);
        assertThat(fifth.retryCount()).isEqualTo(5);
        assertThat(fifth.dead()).isTrue();
    }

    @Test
    void circuitJitterIsWithinZeroToFiveSecondsAndDeterministic() {
        AtomicLong j = new AtomicLong();
        OutboxFailurePolicy p = new OutboxFailurePolicy(P, j::get);
        j.set(0);
        assertThat(p.circuitDelay()).isEqualTo(Duration.ofSeconds(30));
        j.set(5000);
        assertThat(p.circuitDelay()).isEqualTo(Duration.ofSeconds(35));
        j.set(5001);
        assertThatThrownBy(p::circuitDelay).isInstanceOf(IllegalStateException.class);
        j.set(-1);
        assertThatThrownBy(p::circuitDelay).isInstanceOf(IllegalStateException.class);

        OutboxFailurePolicy random = new OutboxFailurePolicy(P);
        for (int i = 0; i < 500; i++) {
            assertThat(random.circuitDelay()).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(35));
        }
    }

    // ================================================================== 서킷 차단

    @Test
    void circuitOpenWithoutHttpIsAReleaseNotAFailure() {
        AnalyticsException.CircuitOpen open = new AnalyticsException.CircuitOpen(EP, "r1", null, null);
        OutboxFailurePolicy.Decision d = POLICY.classify(open);
        assertThat(d).isInstanceOf(OutboxFailurePolicy.Release.class);
        OutboxFailurePolicy.Release r = (OutboxFailurePolicy.Release) d;
        assertThat(r.lastError()).isEqualTo("CIRCUIT_OPEN");
        assertThat(r.delay()).isEqualTo(Duration.ofMillis(31_234));
    }

    @Test
    void circuitOpenAfterARealFailureCountsOnceAndWaitsAtLeastTheCircuitDelay() throws Exception {
        AnalyticsException.Unavailable first = unavailable(AnalyticsFailureKind.SERVER_ERROR, 503);
        AnalyticsException.CircuitOpen open = new AnalyticsException.CircuitOpen(EP, "r1", first, null);
        java.lang.reflect.Method m = AnalyticsException.class.getDeclaredMethod("recordAttempts", int.class);
        m.setAccessible(true);
        m.invoke(open, 1);

        OutboxFailurePolicy.Fail f = fail(open);
        assertThat(f.code()).isEqualTo(OutboxErrorCode.SERVER_ERROR);
        assertThat(f.lastError()).isEqualTo("SERVER_ERROR:503:CIRCUIT_OPEN");
        // 1번째 실패의 백오프(10초)보다 서킷 대기(31.234초)가 길다
        assertThat(POLICY.next(f, 0).delay()).isEqualTo(Duration.ofMillis(31_234));
        // 4번째 실패의 백오프(80초)가 더 길면 백오프
        assertThat(POLICY.next(f, 3).delay()).isEqualTo(Duration.ofSeconds(80));
        assertThat(POLICY.next(f, 4).dead()).isTrue();
    }

    // ================================================================== 오류별 분류

    @Test
    void generalFailuresAndPermanentFailuresAreSeparated() {
        assertThat(fail(unavailable(AnalyticsFailureKind.CONNECTION_FAILURE, null)).lastError()).isEqualTo("CONNECTION_FAILURE");
        assertThat(fail(unavailable(AnalyticsFailureKind.TIMEOUT, null)).lastError()).isEqualTo("TIMEOUT");
        assertThat(fail(unavailable(AnalyticsFailureKind.SERVER_ERROR, 500)).lastError()).isEqualTo("SERVER_ERROR:500");

        OutboxFailurePolicy.Fail unauthorized = fail(new AnalyticsException.Rejected(AnalyticsFailureKind.UNAUTHORIZED, EP,
                "r1", 401, "UNAUTHORIZED", List.of()));
        assertThat(unauthorized.code().permanent()).isFalse();
        assertThat(POLICY.next(unauthorized, 0).dead()).isFalse();

        OutboxFailurePolicy.Fail invalid = fail(new AnalyticsException.Rejected(AnalyticsFailureKind.INVALID_REQUEST, EP,
                "r1", 400, "INVALID_REQUEST", List.of("targets.0.secret_field")));
        assertThat(invalid.lastError()).isEqualTo("INVALID_REQUEST:400");   // Python이 준 필드 경로는 저장하지 않는다
        OutboxFailurePolicy.Next dead = POLICY.next(invalid, 0);
        assertThat(dead.dead()).isTrue();
        assertThat(dead.retryCount()).isEqualTo(1);

        OutboxFailurePolicy.Fail violation = fail(new AnalyticsException.ContractViolation(EP, "r1", 200,
                "$.results[3].version must equal the requested target version", null));
        assertThat(violation.lastError())
                .isEqualTo("CONTRACT_VIOLATION:$.results[3].version must equal the requested target version");
        assertThat(POLICY.next(violation, 2).dead()).isTrue();

        OutboxFailurePolicy.Fail unhandled422 = fail(new AnalyticsException.Rejected(
                AnalyticsFailureKind.INSUFFICIENT_TRANSACTION_DATA, EP, "r1", 422, "INSUFFICIENT_TRANSACTION_DATA", List.of()));
        assertThat(unhandled422.code()).isEqualTo(OutboxErrorCode.UNEXPECTED_ERROR);   // 성공으로 보지 않음
    }

    @Test
    void usageReasonsMapToDistinctCodes() {
        assertThat(usage(AnalyticsException.UsageReason.NOT_CONFIGURED)).isEqualTo(OutboxErrorCode.USAGE_NOT_CONFIGURED);
        assertThat(usage(AnalyticsException.UsageReason.TRANSACTION_ACTIVE)).isEqualTo(OutboxErrorCode.USAGE_TRANSACTION_ACTIVE);
        assertThat(usage(AnalyticsException.UsageReason.INVALID_REQUEST_ID)).isEqualTo(OutboxErrorCode.USAGE_INVALID_REQUEST_ID);
        assertThat(usage(AnalyticsException.UsageReason.REQUEST_LIMIT_EXCEEDED)).isEqualTo(OutboxErrorCode.USAGE_REQUEST_LIMIT);
        assertThat(OutboxErrorCode.USAGE_NOT_CONFIGURED.permanent()).isFalse();
        assertThat(OutboxErrorCode.USAGE_TRANSACTION_ACTIVE.permanent()).isTrue();
        assertThat(OutboxErrorCode.USAGE_INVALID_REQUEST_ID.permanent()).isTrue();
        assertThat(OutboxErrorCode.USAGE_REQUEST_LIMIT.permanent()).isTrue();
    }

    private static OutboxErrorCode usage(AnalyticsException.UsageReason reason) {
        return fail(new AnalyticsException.Usage(reason, EP, "r1", "detail")).code();
    }

    @Test
    void stageFailuresDbErrorsAndUnknownExceptions() {
        assertThat(fail(new StageFailure(OutboxErrorCode.FORECAST_OUT_OF_RANGE)).code().permanent()).isTrue();
        OutboxFailurePolicy.Fail mismatch = fail(new StageFailure(OutboxErrorCode.VERSION_MISMATCH_LIMIT, "LEDGER_CHANGED"));
        assertThat(mismatch.lastError()).isEqualTo("VERSION_MISMATCH_LIMIT:LEDGER_CHANGED");
        OutboxFailurePolicy.Next mismatchNext = POLICY.next(mismatch, 2);
        assertThat(mismatchNext.dead()).isTrue();
        assertThat(mismatchNext.retryCount()).isEqualTo(2);   // D2: 장애 횟수와 분리
        OutboxFailurePolicy.Next otherPermanent = POLICY.next(fail(new StageFailure(OutboxErrorCode.FORECAST_OUT_OF_RANGE)), 2);
        assertThat(otherPermanent.retryCount()).isEqualTo(3);   // 다른 즉시 DEAD는 기존대로 +1
        assertThatThrownBy(() -> new StageFailure(OutboxErrorCode.CIRCUIT_OPEN)).isInstanceOf(IllegalArgumentException.class);

        OutboxFailurePolicy.Fail deadlock = fail(new CannotAcquireLockException("x",
                new SQLException("deadlock detected", "40P01")));
        assertThat(deadlock.lastError()).isEqualTo("DB_ERROR:40P01");
        assertThat(deadlock.code().permanent()).isFalse();
        assertThat(fail(new DataIntegrityViolationException("no sql state")).lastError()).isEqualTo("DB_ERROR");

        OutboxFailurePolicy.Fail unknown = fail(new IllegalStateException("boom"));
        assertThat(unknown.lastError()).isEqualTo("UNEXPECTED_ERROR:IllegalStateException");
        assertThat(POLICY.next(unknown, 0).dead()).isFalse();   // 성공·PUBLISHED로 처리하지 않고 일반 실패
        assertThat(unknown.code().autoRecoverable()).isFalse();
        assertThat(fail(new RuntimeException() { private static final long serialVersionUID = 1L; }).lastError())
                .isEqualTo("UNEXPECTED_ERROR");   // 익명 클래스 이름은 남기지 않음
    }

    @Test
    void payloadInvalidAndInputTooLargeAreImmediatelyDeadAndNotAutoRecoverable() {   // P5 K3
        for (OutboxErrorCode code : List.of(OutboxErrorCode.PAYLOAD_INVALID, OutboxErrorCode.INPUT_TOO_LARGE)) {
            assertThat(code.permanent()).isTrue();
            assertThat(code.autoRecoverable()).isFalse();
            OutboxFailurePolicy.Fail f = fail(new StageFailure(code, "ANOMALY trigger is not supported"));
            assertThat(f.code()).isEqualTo(code);
            OutboxFailurePolicy.Next next = POLICY.next(f, 0);
            assertThat(next.dead()).isTrue();
            assertThat(next.retryCount()).isEqualTo(1);   // 기존 즉시 DEAD와 같이 +1 (VERSION_MISMATCH_LIMIT만 예외)
            assertThat(next.delay()).isEqualTo(Duration.ZERO);
            assertThat(OutboxErrorCode.fromStored(f.lastError())).contains(code);
        }
        assertThat(fail(new StageFailure(OutboxErrorCode.PAYLOAD_INVALID, "CLASSIFY a{\"x\":1}")).lastError())
                .isEqualTo("PAYLOAD_INVALID:CLASSIFY a??x?:1?");   // 허용 문자 밖은 ?로 정제
        assertThat(fail(new StageFailure(OutboxErrorCode.INPUT_TOO_LARGE, "CLASSIFY_WINDOW")).lastError())
                .isEqualTo("INPUT_TOO_LARGE:CLASSIFY_WINDOW");
    }

    // ================================================================== last_error 보호

    @Test
    void lastErrorNeverContainsMessagesAndIsAtMostFiveHundredCharacters() {
        String secret = "token=" + UUID.randomUUID() + " password=hunter2 desc=비밀 가맹점 \"quoted\"";
        List<Throwable> cases = List.of(
                new IllegalStateException(secret),
                new RuntimeException(secret, new SQLException(secret, "XX000")),
                new AnalyticsException.Unavailable(AnalyticsFailureKind.SERVER_ERROR, EP, "r1", 500,
                        new RuntimeException(secret)),
                new AnalyticsException.Rejected(AnalyticsFailureKind.INVALID_REQUEST, EP, "r1", 400, "INVALID_REQUEST",
                        List.of(secret)));
        for (Throwable t : cases) {
            String stored = fail(t).lastError();
            assertThat(stored).doesNotContain("token=", "hunter2", "비밀", "\"").hasSizeLessThanOrEqualTo(500);
        }
        String sanitized = OutboxFailurePolicy.lastError(OutboxErrorCode.CONTRACT_VIOLATION, secret + "x".repeat(900));
        assertThat(sanitized).hasSize(500).doesNotContain("\"", "비밀");
        assertThat(OutboxFailurePolicy.lastError(OutboxErrorCode.TIMEOUT, null)).isEqualTo("TIMEOUT");
        assertThat(OutboxErrorCode.fromStored("SERVER_ERROR:503:CIRCUIT_OPEN")).contains(OutboxErrorCode.SERVER_ERROR);
        assertThat(OutboxErrorCode.fromStored("SOMETHING_ELSE")).isEmpty();
    }
}
