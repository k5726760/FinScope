package com.soloproject.backend.analysis.classify;

import java.sql.Array;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analysis.classify.ClassificationInput.Row;
import com.soloproject.backend.analysis.classify.ClassificationInput.Source;

import tools.jackson.databind.JsonNode;

/**
 * CLASSIFY 입력 읽기 (P5 5-4 Q7·N6·D4). relay가 연 읽기 전용 REPEATABLE READ 트랜잭션 안에서만 부른다(한 스냅샷).
 * 모든 조회에 {@code user_id} 조건을 건다 (AGENTS §5).
 * <p>
 * <b>분류 적격</b>(대상·이력 공통): 지출, 일반 거래(취소 행 아님), 카드대금 아님, 삭제 안 됨. 환불 매칭된 원거래
 * ({@code REFUND_MATCHED}, NORMAL·분류값 유지)는 포함한다. 대상에서는 사용자 확정 거래를 빼고, 이력에는 넣는다.
 * <p>
 * <b>재분류 범위</b>: (정규화 가맹점 d, 달 m)이 바뀌면 같은 d의 m, m+1, m+2 달 적격 거래. 영향 키는
 * {@code classification_affected}(변경 전·후), 지금의 대상 거래, CSV 새 행에서 모은다. 레거시 수동 이벤트(새 키 없음)는
 * {@code affected}의 날짜 달부터 3개월 동안의 사용자 적격 거래를 가맹점과 관계없이 다시 분류한다(변경 전 가맹점을 모르므로).
 */
@Component
public class ClassificationInputReader {

    static final String CLASSIFIABLE = "t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.deleted_at IS NULL "
            + "AND (t.exclusion_reason IS NULL OR t.exclusion_reason <> 'CARD_PAYMENT')";
    private static final String COLUMNS = """
            t.id, t.version, t.transacted_on, t.normalized_description, t.category, t.amount_krw, t.is_user_overridden,
            t.expense_type, t.classification_reason, t.billing_day, t.is_anomaly,
            (t.anomaly_reason IS NOT NULL OR t.anomaly_score IS NOT NULL) AS anomaly_present, t.import_id""";
    private static final Set<String> TRIGGERS = Set.of("CSV_IMPORTED", "MANUAL_CREATED", "MANUAL_UPDATED",
            "MANUAL_DELETED");

    /** 페이로드가 계약과 다르다 (어느 규칙인지만 담는다) */
    public static final class InvalidPayloadException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidPayloadException(String rule) {
            super(rule);
        }
    }

    /** 영향 키: description이 null이면 가맹점 무관(레거시) */
    record Key(String description, YearMonth month) {
    }

    /** 해석한 페이로드 */
    record Parsed(Source source, List<Key> classificationKeys, List<YearMonth> legacyMonths) {
    }

    /** 대상과 pool */
    record Selection(List<Row> targets, List<Row> pool) {
    }

    private static final RowMapper<Row> ROW = (rs, n) -> new Row(rs.getLong("id"), rs.getLong("version"),
            rs.getObject("transacted_on", LocalDate.class), rs.getString("normalized_description"),
            rs.getString("category"), rs.getLong("amount_krw"), rs.getBoolean("is_user_overridden"),
            rs.getString("expense_type"), rs.getString("classification_reason"), (Integer) intOrNull(rs, "billing_day"),
            rs.getBoolean("is_anomaly"), rs.getBoolean("anomaly_present"), (Long) rs.getObject("import_id"));

    private final JdbcTemplate jdbc;

    public ClassificationInputReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ================================================================== 페이로드

    Parsed parse(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw new InvalidPayloadException("payload must be an object");
        }
        JsonNode trig = payload.get("trigger");
        if (trig == null || !trig.isString() || !TRIGGERS.contains(trig.asString())) {
            throw new InvalidPayloadException("trigger is not supported");   // 받은 값은 남기지 않는다
        }
        String trigger = trig.asString();
        boolean csv = "CSV_IMPORTED".equals(trigger);
        List<Long> ids = longs(payload, "transaction_ids", !csv);
        List<Map<String, String>> affected = affected(payload);
        Long importId = null;
        Map<String, Object> csvInfo = new LinkedHashMap<>();
        if (csv) {
            importId = positiveLong(payload, "import_id");
            copyIf(payload, csvInfo, "inserted_count", JsonNode::isIntegralNumber);
            copyIf(payload, csvInfo, "coverage_expanded", JsonNode::isBoolean);
            copyIf(payload, csvInfo, "period_start", JsonNode::isString);
            copyIf(payload, csvInfo, "period_end", JsonNode::isString);
        }
        JsonNode ca = payload.get("classification_affected");
        boolean legacy = ca == null && !csv;
        if (legacy && "MANUAL_DELETED".equals(trigger)) {
            // 삭제가 ClassificationRequested가 된 것은 5-4부터이고 그때부터 항상 이 키를 넣는다
            throw new InvalidPayloadException("classification_affected is required for MANUAL_DELETED");
        }
        List<Key> keys = new ArrayList<>();
        if (ca != null) {
            if (!ca.isArray()) {
                throw new InvalidPayloadException("classification_affected must be an array");
            }
            for (JsonNode e : ca) {
                JsonNode d = e == null ? null : e.get("normalized_description");
                if (d == null || !d.isString() || d.asString().isEmpty()) {
                    throw new InvalidPayloadException("classification_affected[].normalized_description must be a string");
                }
                keys.add(new Key(d.asString(), YearMonth.from(date(e, "classification_affected[].date"))));
            }
        }
        List<YearMonth> legacyMonths = new ArrayList<>();
        if (legacy) {
            for (Map<String, String> a : affected) {
                legacyMonths.add(YearMonth.from(LocalDate.parse(a.get("date"))));
            }
        }
        return new Parsed(new Source(trigger, ids, affected, importId, csvInfo, legacy), keys, legacyMonths);
    }

    private static List<Long> longs(JsonNode payload, String name, boolean required) {
        JsonNode v = payload.get(name);
        if (v == null) {
            if (required) {
                throw new InvalidPayloadException(name + " is required");
            }
            return List.of();
        }
        if (!v.isArray()) {
            throw new InvalidPayloadException(name + " must be an array");
        }
        List<Long> out = new ArrayList<>();
        for (JsonNode e : v) {
            if (e == null || !e.isIntegralNumber() || !e.canConvertToLong() || e.longValue() < 1) {
                throw new InvalidPayloadException(name + "[] must be positive integers");
            }
            out.add(e.longValue());
        }
        return out;
    }

    private static long positiveLong(JsonNode payload, String name) {
        JsonNode v = payload.get(name);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong() || v.longValue() < 1) {
            throw new InvalidPayloadException(name + " must be a positive integer");
        }
        return v.longValue();
    }

    private static List<Map<String, String>> affected(JsonNode payload) {
        JsonNode v = payload.get("affected");
        if (v == null || !v.isArray()) {
            throw new InvalidPayloadException("affected must be an array");
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (JsonNode e : v) {
            JsonNode c = e == null ? null : e.get("category");
            if (c == null || !c.isString()) {
                throw new InvalidPayloadException("affected[].category must be a string");
            }
            Map<String, String> m = new LinkedHashMap<>();
            m.put("category", c.asString());
            m.put("date", date(e, "affected[].date").toString());
            out.add(m);
        }
        return out;
    }

    private static LocalDate date(JsonNode obj, String path) {
        JsonNode d = obj.get("date");
        if (d == null || !d.isString()) {
            throw new InvalidPayloadException(path + " must be a YYYY-MM-DD string");
        }
        try {
            return LocalDate.parse(d.asString());
        } catch (DateTimeParseException e) {
            throw new InvalidPayloadException(path + " must be a YYYY-MM-DD string");
        }
    }

    private static void copyIf(JsonNode payload, Map<String, Object> out, String name,
                               java.util.function.Predicate<JsonNode> type) {
        JsonNode v = payload.get(name);
        if (v == null) {
            return;
        }
        if (!type.test(v)) {
            throw new InvalidPayloadException(name + " has a wrong type");
        }
        out.put(name, v.isIntegralNumber() ? (Object) v.longValue() : v.isBoolean() ? (Object) v.booleanValue()
                : v.asString());
    }

    // ================================================================== 대상·pool 선정

    Selection select(long userId, Parsed parsed) {
        Source src = parsed.source();
        Map<Long, Row> targets = new TreeMap<>();
        Set<Key> keys = new LinkedHashSet<>(parsed.classificationKeys());
        boolean manual = !"CSV_IMPORTED".equals(src.trigger());
        if (manual && !src.transactionIds().isEmpty()) {
            for (Row r : query("t.id = ANY(?)", userId, longArray(src.transactionIds()))) {   // 지금 값 (삭제·부적격은 빠짐)
                targets.put(r.id(), r);
                keys.add(new Key(r.normalizedDescription(), r.month()));
            }
        }
        if (src.importId() != null) {
            for (Row r : query("t.import_id = ?", userId, src.importId())) {   // 이 import가 실제로 넣은 행만
                targets.put(r.id(), r);
                keys.add(new Key(r.normalizedDescription(), r.month()));
            }
        }
        // 같은 가맹점의 그 달 + 이후 2개월
        Map<String, List<YearMonth>> byDescription = new LinkedHashMap<>();
        for (Key k : keys) {
            byDescription.computeIfAbsent(k.description(), d -> new ArrayList<>()).add(k.month());
        }
        if (!byDescription.isEmpty()) {
            YearMonth min = keys.stream().map(Key::month).min(YearMonth::compareTo).orElseThrow();
            YearMonth max = keys.stream().map(Key::month).max(YearMonth::compareTo).orElseThrow().plusMonths(2);
            for (Row r : query("t.normalized_description = ANY(?) AND t.transacted_on BETWEEN ? AND ?", userId,
                    textArray(byDescription.keySet()), Date.valueOf(min.atDay(1)), Date.valueOf(max.atEndOfMonth()))) {
                if (inImpact(byDescription.get(r.normalizedDescription()), r.month())) {
                    targets.put(r.id(), r);
                }
            }
        }
        // 레거시: 변경 전 가맹점을 모르므로 그 달부터 3개월의 모든 적격 거래
        if (!parsed.legacyMonths().isEmpty()) {
            YearMonth min = parsed.legacyMonths().stream().min(YearMonth::compareTo).orElseThrow();
            YearMonth max = parsed.legacyMonths().stream().max(YearMonth::compareTo).orElseThrow().plusMonths(2);
            for (Row r : query("t.transacted_on BETWEEN ? AND ?", userId, Date.valueOf(min.atDay(1)),
                    Date.valueOf(max.atEndOfMonth()))) {
                if (inImpact(parsed.legacyMonths(), r.month())) {
                    targets.put(r.id(), r);
                }
            }
        }
        targets.values().removeIf(Row::userOverridden);   // 사용자 확정값은 자동 분류로 덮어쓰지 않는다
        if (targets.isEmpty()) {
            return new Selection(List.of(), List.of());
        }
        // pool: 대상 가맹점의 [가장 이른 대상 달 − 2개월 1일, 가장 늦은 대상 달 말일] 적격 거래 (확정 거래 포함)
        Set<String> descriptions = new LinkedHashSet<>();
        targets.values().forEach(r -> descriptions.add(r.normalizedDescription()));
        YearMonth min = targets.values().stream().map(Row::month).min(YearMonth::compareTo).orElseThrow().minusMonths(2);
        YearMonth max = targets.values().stream().map(Row::month).max(YearMonth::compareTo).orElseThrow();
        List<Row> pool = query("t.normalized_description = ANY(?) AND t.transacted_on BETWEEN ? AND ?", userId,
                textArray(descriptions), Date.valueOf(min.atDay(1)), Date.valueOf(max.atEndOfMonth()));
        return new Selection(List.copyOf(targets.values()), pool);
    }

    private static boolean inImpact(List<YearMonth> changedMonths, YearMonth month) {
        if (changedMonths == null) {
            return false;
        }
        for (YearMonth m : changedMonths) {
            if (!month.isBefore(m) && !month.isAfter(m.plusMonths(2))) {
                return true;
            }
        }
        return false;
    }

    // ================================================================== SQL

    private record ArrayParam(String type, Object[] values) {
    }

    private static ArrayParam longArray(Collection<Long> v) {
        return new ArrayParam("bigint", v.toArray());
    }

    private static ArrayParam textArray(Collection<String> v) {
        return new ArrayParam("text", v.toArray());
    }

    private List<Row> query(String condition, long userId, Object... params) {
        String sql = "SELECT " + COLUMNS + " FROM transactions t WHERE t.user_id = ? AND " + CLASSIFIABLE + " AND "
                + condition + " ORDER BY t.id";
        return jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(sql);
            ps.setLong(1, userId);
            for (int i = 0; i < params.length; i++) {
                if (params[i] instanceof ArrayParam a) {
                    Array arr = con.createArrayOf(a.type(), a.values());
                    ps.setArray(i + 2, arr);
                } else {
                    ps.setObject(i + 2, params[i]);
                }
            }
            return ps;
        }, ROW);
    }

    private static Object intOrNull(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

    /** prepare 시점의 원장 버전 (같은 스냅샷) */
    long ledgerVersion(long userId) {
        Long v = jdbc.queryForObject("SELECT ledger_version FROM users WHERE id = ?", Long.class, userId);
        if (v == null) {
            throw new IllegalStateException("user missing");
        }
        return v;
    }
}
