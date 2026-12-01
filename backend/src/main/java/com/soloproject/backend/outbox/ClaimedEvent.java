package com.soloproject.backend.outbox;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * 이 작업자가 선점한 이벤트 하나 (SCHEMA §7).
 *
 * @param token          이번 선점의 claim_token (선점마다 새로 만든다)
 * @param claimedAt      이번 선점 시각. 연장 상한은 {@code claimedAt + leaseCap}이고 다시 선점하면 새 수명이 된다
 * @param retryCount     선점한 뒤의 retry_count (만료 재선점이면 이미 +1)
 * @param reclaimed      만료된 PROCESSING을 다시 선점했는가
 * @param payload        업무 페이로드 + {@code _relay} 메타데이터 원문 (로그에 남기지 않는다)
 */
public record ClaimedEvent(long id, UUID eventId, long userId, String aggregateType, long aggregateId,
                           OutboxEventType eventType, JsonNode payload, int retryCount, boolean reclaimed,
                           UUID token, Instant claimedAt, Instant lockedUntil, Instant createdAt) {

    @Override
    public String toString() { // 페이로드는 거래 정보를 담을 수 있어 남기지 않는다 (AGENTS §5)
        return "ClaimedEvent[id=" + id + ", eventId=" + eventId + ", userId=" + userId + ", type=" + eventType
                + ", retryCount=" + retryCount + ", reclaimed=" + reclaimed + "]";
    }
}
