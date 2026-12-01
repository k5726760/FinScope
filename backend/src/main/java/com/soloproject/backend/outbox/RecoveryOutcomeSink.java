package com.soloproject.backend.outbox;

import java.util.UUID;

/**
 * 복구 계보 이벤트의 처리 결과를 복구 상태에 남기는 지점 (P5 5-8 M5). {@link OutboxRelay}가 저장 트랜잭션 안에서,
 * 처리기 apply와 다음 단계·재예약 이벤트 INSERT 뒤, PUBLISHED 전환 직전에 부른다. 같은 트랜잭션이라
 * PUBLISHED가 실패하거나 선점을 잃으면 업무 변경·후속 이벤트와 함께 롤백된다.
 * <p>
 * 잠금 순서: relay가 ⓪ 이벤트 행을, 처리기가 ① users(② 프로필)를 이미 잡았으므로 구현은 ④ 복구 행만 잠근다.
 * 계보가 맞지 않으면 예외를 던져 저장 전체를 롤백한다(조용히 성공 처리하지 않는다).
 */
public interface RecoveryOutcomeSink {

    /** 기존 테스트 구성용: 아무것도 기록하지 않는다. 운영 구성에서는 쓰지 않는다 ({@code OutboxRelayConfig}) */
    RecoveryOutcomeSink NONE = (event, meta, outcome, newEventId) -> { };

    /**
     * @param newEventId 이 트랜잭션에서 기록한 다음 단계 또는 재예약 이벤트 (없으면 null)
     */
    void record(ClaimedEvent event, RelayMetadata meta, StageOutcome outcome, UUID newEventId);
}
