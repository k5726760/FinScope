package com.soloproject.backend.recovery;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import com.soloproject.backend.outbox.OutboxErrorCode;

/**
 * DEAD 이벤트 자동 복구 판정 (P5 5-8 M2·M4). 순수 Java. 기존 relay의 재시도·retry_count·DEAD 전환 정책은 바꾸지 않고,
 * 5-8 복구 스윕에만 적용한다.
 * <ol>
 *   <li>필요조건: {@link OutboxErrorCode#autoRecoverable()}(기존 값, 변경 없음). false·알 수 없는 코드는 MANUAL.</li>
 *   <li>추가 조건(이 클래스): {@code UNAUTHORIZED}는 autoRecoverable=true여도 MANUAL(설정이 있다고 토큰이 맞다는 근거가 없다).
 *       {@code USAGE_NOT_CONFIGURED}는 필수 설정이 갖춰질 때까지 HOLD. 같은 JVM의 서킷이 OPEN이면 HOLD
 *       (HTTP health 호출 없음, 다른 인스턴스의 서킷 상태는 알 수 없다). HOLD는 attempt를 쓰지 않는다.</li>
 * </ol>
 * 대기: 1차 = 최초 실패(또는 발견) + 1시간, 2차 = 직전 실제 재실패 + 6시간, 3차 = + 24시간, 그 뒤 EXHAUSTED.
 */
public final class RecoveryPolicy {

    public static final int MAX_ATTEMPTS = 3;
    static final Duration[] DELAYS = {Duration.ofHours(1), Duration.ofHours(6), Duration.ofHours(24)};
    /** HOLD 뒤 다시 볼 때까지 (뒤쪽 행이 밀리지 않게 예정 시각을 미룬다, attempt는 그대로) */
    public static final Duration HOLD_DELAY = Duration.ofMinutes(10);

    private RecoveryPolicy() {
    }

    public enum Kind { AUTO, HOLD, MANUAL }

    /** @param reason MANUAL·HOLD 사유 (고정 코드, 50자 이하) */
    public record Decision(Kind kind, String reason) {
        public Decision {
            Objects.requireNonNull(kind, "kind");
        }

        static Decision auto() {
            return new Decision(Kind.AUTO, null);
        }
    }

    /** 실행 시점 조건 */
    public record Context(boolean analyticsConfigured, boolean circuitOpen) {
    }

    /** DEAD의 {@code last_error}만으로 정하는 정적 판정 (발견 단계): MANUAL 여부 */
    public static Decision classify(String lastError) {
        Optional<OutboxErrorCode> code = OutboxErrorCode.fromStored(lastError);
        if (code.isEmpty()) {
            return new Decision(Kind.MANUAL, "UNKNOWN_ERROR_CODE");
        }
        OutboxErrorCode c = code.get();
        if (c == OutboxErrorCode.UNAUTHORIZED) {
            return new Decision(Kind.MANUAL, c.name());
        }
        if (!c.autoRecoverable()) {
            return new Decision(Kind.MANUAL, c.name());
        }
        return Decision.auto();
    }

    /** 복구 이벤트를 만들기 직전 판정 (정적 판정 + 실행 조건) */
    public static Decision evaluate(String lastError, Context context) {
        Decision d = classify(lastError);
        if (d.kind() != Kind.AUTO) {
            return d;
        }
        OutboxErrorCode c = OutboxErrorCode.fromStored(lastError).orElseThrow();
        if (c == OutboxErrorCode.USAGE_NOT_CONFIGURED && !context.analyticsConfigured()) {
            return new Decision(Kind.HOLD, "NOT_CONFIGURED");
        }
        if (context.circuitOpen()) {
            return new Decision(Kind.HOLD, "CIRCUIT_OPEN");
        }
        return Decision.auto();
    }

    /**
     * 다음 시도 가능 시각.
     *
     * @param attemptsDone 지금까지 만든 복구 이벤트 수 (0~2)
     * @param failedAt     0이면 최초 실패(또는 발견) 시각, 아니면 직전 실제 재실패 시각
     */
    public static Instant nextAttemptAt(int attemptsDone, Instant failedAt) {
        if (attemptsDone < 0 || attemptsDone >= MAX_ATTEMPTS) {
            throw new IllegalArgumentException("attemptsDone must be 0.." + (MAX_ATTEMPTS - 1));
        }
        return failedAt.plus(DELAYS[attemptsDone]);
    }
}
