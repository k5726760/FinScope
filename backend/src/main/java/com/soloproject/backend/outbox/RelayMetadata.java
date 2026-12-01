package com.soloproject.backend.outbox;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * 페이로드의 relay 메타데이터. 업무 페이로드와 섞이지 않게 예약 키 {@value #KEY} 아래에만 둔다 (P5 Q6·K7).
 * <pre>
 * "_relay": {
 *   "reschedule_count": 0~5,          버전 불일치 재예약 횟수 (없으면 0, P2·P3 이벤트 호환)
 *   "rescheduled_from": "&lt;event_id&gt;", 이 이벤트를 다시 기록하게 만든 이전 이벤트
 *   "parent_event_id":  "&lt;event_id&gt;", 이 단계를 기록한 앞 단계 이벤트 (파이프라인 계보)
 *   "recovery": {                       DEAD 복구 계보 (5-8 스윕이 만들고, relay는 그대로 승계만 한다)
 *     "root_dead_event_id": "&lt;event_id&gt;",  계보의 최초 DEAD 이벤트. 복구 이벤트가 다시 DEAD가 돼도 바뀌지 않는다
 *     "recovery_of":        "&lt;event_id&gt;",  이 복구 시도가 다시 실행하는 DEAD 이벤트
 *     "attempt":            1~3                 최초 DEAD 기준 몇 번째 자동 복구 시도인가 (재예약 횟수와 별개)
 *   }
 * }
 * </pre>
 * 승계 규칙: 재예약 → recovery·parent 그대로, reschedule_count +1, rescheduled_from = 현재 이벤트.
 * 다음 단계 → recovery 그대로, reschedule_count 0(생략), parent_event_id = 현재 이벤트.
 * 복구 이벤트가 있다는 것만으로 복구 완료로 보지 않는다(완료 판단은 5-8).
 */
public record RelayMetadata(int rescheduleCount, UUID rescheduledFrom, UUID parentEventId, Recovery recovery) {

    public static final String KEY = "_relay";
    public static final int MAX_RECOVERY_ATTEMPTS = 3;
    public static final RelayMetadata NONE = new RelayMetadata(0, null, null, null);

    public record Recovery(UUID rootDeadEventId, UUID recoveryOf, int attempt) {
    }

    /** 메타데이터가 잘못됨 → {@link OutboxErrorCode#RELAY_METADATA_INVALID} (어느 규칙인지만 담는다) */
    public static final class InvalidException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidException(String rule) {
            super(rule);
        }
    }

    /**
     * @param maxReschedules reschedule_count 상한 (이보다 크면 잘못된 값)
     */
    public static RelayMetadata parse(JsonNode payload, int maxReschedules) {
        if (payload == null || !payload.isObject()) {
            throw new InvalidException("payload must be an object");
        }
        JsonNode meta = payload.get(KEY);
        if (meta == null || meta.isMissingNode()) {
            return NONE;
        }
        if (!meta.isObject()) {
            throw new InvalidException(KEY + " must be an object");
        }
        int count = 0;
        JsonNode c = meta.get("reschedule_count");
        if (c != null) {
            if (!c.isIntegralNumber() || !c.canConvertToInt() || c.intValue() < 0 || c.intValue() > maxReschedules) {
                throw new InvalidException(KEY + ".reschedule_count must be an integer between 0 and " + maxReschedules);
            }
            count = c.intValue();
        }
        UUID from = uuid(meta, "rescheduled_from", KEY);
        UUID parent = uuid(meta, "parent_event_id", KEY);
        Recovery recovery = null;
        JsonNode r = meta.get("recovery");
        if (r != null) {
            if (!r.isObject()) {
                throw new InvalidException(KEY + ".recovery must be an object");
            }
            UUID root = uuid(r, "root_dead_event_id", KEY + ".recovery");
            UUID of = uuid(r, "recovery_of", KEY + ".recovery");
            JsonNode a = r.get("attempt");
            if (root == null || of == null || a == null || !a.isIntegralNumber() || !a.canConvertToInt()
                    || a.intValue() < 1 || a.intValue() > MAX_RECOVERY_ATTEMPTS) {
                throw new InvalidException(KEY + ".recovery needs root_dead_event_id, recovery_of and attempt 1.."
                        + MAX_RECOVERY_ATTEMPTS);
            }
            recovery = new Recovery(root, of, a.intValue());
        }
        return new RelayMetadata(count, from, parent, recovery);
    }

    private static UUID uuid(JsonNode obj, String name, String path) {
        JsonNode v = obj.get(name);
        if (v == null) {
            return null;
        }
        if (!v.isString()) {
            throw new InvalidException(path + "." + name + " must be a UUID string");
        }
        try {
            return UUID.fromString(v.asString());
        } catch (IllegalArgumentException e) {
            throw new InvalidException(path + "." + name + " must be a UUID string");
        }
    }

    /** 재예약 이벤트의 메타데이터 */
    public RelayMetadata forReschedule(UUID currentEventId) {
        return new RelayMetadata(rescheduleCount + 1, currentEventId, parentEventId, recovery);
    }

    /** 다음 단계 이벤트의 메타데이터 */
    public RelayMetadata forNextStage(UUID currentEventId) {
        return new RelayMetadata(0, null, currentEventId, recovery);
    }

    /** {@code _relay} 값 (비어 있으면 null) */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (rescheduleCount > 0) {
            m.put("reschedule_count", rescheduleCount);
        }
        if (rescheduledFrom != null) {
            m.put("rescheduled_from", rescheduledFrom.toString());
        }
        if (parentEventId != null) {
            m.put("parent_event_id", parentEventId.toString());
        }
        if (recovery != null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("root_dead_event_id", recovery.rootDeadEventId().toString());
            r.put("recovery_of", recovery.recoveryOf().toString());
            r.put("attempt", recovery.attempt());
            m.put("recovery", r);
        }
        return m.isEmpty() ? null : m;
    }

    /** 업무 페이로드(예약 키 제외) + 이 메타데이터 */
    public Map<String, Object> merge(JsonNode businessPayload) {
        Map<String, Object> out = businessFields(businessPayload);
        Map<String, Object> meta = toMap();
        if (meta != null) {
            out.put(KEY, meta);
        }
        return out;
    }

    /** 업무 페이로드의 필드(순서 유지). 예약 키는 뺀다 */
    public static Map<String, Object> businessFields(JsonNode payload) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (payload != null && payload.isObject()) {
            for (String name : payload.propertyNames()) {
                if (!KEY.equals(name)) {
                    out.put(name, payload.get(name));
                }
            }
        }
        return out;
    }
}
