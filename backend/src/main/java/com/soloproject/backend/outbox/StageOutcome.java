package com.soloproject.backend.outbox;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@link StageHandler#apply}의 결과 (SPEC §3.0 결과별 저장 조건, P5 Q6·N7). relay가 같은 저장 트랜잭션에서 마무리한다.
 * <ul>
 *   <li>{@link Completed}: 결과 저장 성공. 다음 단계 이벤트(있으면 하나)를 기록하고 현재 이벤트를 PUBLISHED.</li>
 *   <li>{@link Skipped}: 할 일이 없음(예측 422·프로필 없음). PUBLISHED.</li>
 *   <li>{@link Discarded}: 결과를 버림(예측 버전 불일치). PUBLISHED. 버전을 올린 트랜잭션이 이미 새 파이프라인을 남겼다.</li>
 *   <li>{@link Reschedule}: 분류·판정 버전 불일치. 같은 단계를 다시 기록하고 PUBLISHED. 한도를 넘으면 DEAD.</li>
 * </ul>
 * {@code reason}은 로그용 고정 코드({@code [A-Z][A-Z0-9_]{0,49}})만 받는다.
 */
public sealed interface StageOutcome
        permits StageOutcome.Completed, StageOutcome.Skipped, StageOutcome.Discarded, StageOutcome.Reschedule {

    Pattern REASON = Pattern.compile("^[A-Z][A-Z0-9_]{0,49}$");

    static Completed completed() {
        return new Completed(Optional.empty());
    }

    static Completed completedWith(NextEvent next) {
        return new Completed(Optional.of(next));
    }

    record Completed(Optional<NextEvent> next) implements StageOutcome {
        public Completed {
            Objects.requireNonNull(next, "next");
        }
    }

    record Skipped(String reason) implements StageOutcome {
        public Skipped {
            requireReason(reason);
        }
    }

    record Discarded(String reason) implements StageOutcome {
        public Discarded {
            requireReason(reason);
        }
    }

    record Reschedule(String reason) implements StageOutcome {
        public Reschedule {
            requireReason(reason);
        }
    }

    /**
     * 다음 단계 이벤트. 업무 페이로드에 예약 키 {@value RelayMetadata#KEY}를 넣을 수 없다(relay가 붙인다).
     */
    record NextEvent(OutboxEventType type, String aggregateType, long aggregateId, Map<String, ?> payload) {
        public NextEvent {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(aggregateType, "aggregateType");
            payload = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<String, Object>(payload));   // null 값·순서 유지
            if (payload.containsKey(RelayMetadata.KEY)) {
                throw new IllegalArgumentException("payload must not contain " + RelayMetadata.KEY);
            }
        }
    }

    private static void requireReason(String reason) {
        if (reason == null || !REASON.matcher(reason).matches()) {
            throw new IllegalArgumentException("reason must match " + REASON.pattern());
        }
    }
}
