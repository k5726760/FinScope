package com.soloproject.backend.importbatch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * import_batches.warnings 형식 (SCHEMA §3, V2): {@code {"totalCount": n, "items": [...]}}.
 * <ul>
 *   <li>항목은 전부 저장하고 totalCount는 항목 수와 같다. API는 앞의 {@link #API_LIMIT}건만 내보낸다.</li>
 *   <li>REFUND_UNMATCHED: {@code {type, row, reason, refundTransactionId}} — refundTransactionId는 재매칭 때
 *       지울 항목을 정확히 찾기 위한 내부 값이고 API에는 내보내지 않는다.</li>
 *   <li>POSSIBLE_MANUAL_DUPLICATE: {@code {type, row, transactionId}} (transactionId = 수동 거래 id).</li>
 * </ul>
 */
public final class ImportWarnings {

    public static final int API_LIMIT = 100;
    public static final String REFUND_UNMATCHED = "REFUND_UNMATCHED";
    public static final String POSSIBLE_MANUAL_DUPLICATE = "POSSIBLE_MANUAL_DUPLICATE";

    public record Item(String type, int row, String reason, Long transactionId, Long refundTransactionId) {

        static Item refundUnmatched(int row, String reason, long refundTransactionId) {
            return new Item(REFUND_UNMATCHED, row, reason, null, refundTransactionId);
        }

        static Item manualDuplicate(int row, long manualTransactionId) {
            return new Item(POSSIBLE_MANUAL_DUPLICATE, row, null, manualTransactionId, null);
        }

        Item withReason(String newReason) {
            return new Item(type, row, newReason, transactionId, refundTransactionId);
        }
    }

    private ImportWarnings() {
    }

    public static String toJson(JsonMapper mapper, List<Item> items) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("totalCount", items.size());
        List<Map<String, Object>> list = new ArrayList<>();
        for (Item i : items) {
            list.add(toMap(i, true));
        }
        root.put("items", list);
        return mapper.writeValueAsString(root);
    }

    public static List<Item> fromJson(JsonMapper mapper, String json) {
        List<Item> items = new ArrayList<>();
        if (json == null) {
            return items;
        }
        JsonNode node = mapper.readTree(json).get("items");
        if (node == null) {
            return items;
        }
        for (JsonNode n : node) {
            items.add(new Item(n.get("type").asString(), n.get("row").asInt(), text(n, "reason"), number(n, "transactionId"),
                    number(n, "refundTransactionId")));
        }
        return items;
    }

    /** 저장된 전체 건수 (없으면 0) */
    public static int totalCount(JsonMapper mapper, String json) {
        if (json == null) {
            return 0;
        }
        JsonNode n = mapper.readTree(json).get("totalCount");
        return n == null ? 0 : n.asInt();
    }

    /** API §4.2 모양: 앞의 100건, 내부 식별자 제외 */
    public static List<Map<String, Object>> forApi(JsonMapper mapper, String json) {
        return fromJson(mapper, json).stream().limit(API_LIMIT).map(i -> toMap(i, false)).toList();
    }

    private static Map<String, Object> toMap(Item i, boolean internal) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", i.type());
        m.put("row", i.row());
        if (i.reason() != null) {
            m.put("reason", i.reason());
        }
        if (i.transactionId() != null) {
            m.put("transactionId", i.transactionId());
        }
        if (internal && i.refundTransactionId() != null) {
            m.put("refundTransactionId", i.refundTransactionId());
        }
        return m;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    private static Long number(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asLong();
    }
}
