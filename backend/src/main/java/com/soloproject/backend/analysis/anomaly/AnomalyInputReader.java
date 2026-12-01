package com.soloproject.backend.analysis.anomaly;

import java.sql.Array;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Key;
import com.soloproject.backend.analysis.anomaly.AnomalyInput.Row;
import com.soloproject.backend.analysis.anomaly.AnomalyInput.Source;

import tools.jackson.databind.JsonNode;

/**
 * ANOMALY 입력 읽기 (P5 5-5, SPEC §3.C). relay가 연 읽기 전용 REPEATABLE READ 트랜잭션 안에서만 부른다(한 스냅샷).
 * 모든 조회에 {@code user_id} 조건을 건다 (AGENTS §5).
 * <p>
 * <b>판정 적격</b>(대상·기준 분포 공통, {@link #ELIGIBLE}): 지출, 일반 거래, 집계 포함({@code is_excluded = FALSE}:
 * 카드대금·삭제·취소 행·환불 매칭 원거래 제외), {@code VARIABLE}. 사용자 확정 VARIABLE과 과거 이상 지출은 포함한다.
 * CLASSIFY의 이력 조건(환불 원거래·FIXED·미분류 포함)과 다르다.
 * <p>
 * <b>대상</b>: ① payload {@code transaction_ids} 중 지금 적격인 거래 ② CSV면 그 import가 넣은 적격 행 ③ 영향 키
 * (카테고리 c, 날짜 d)마다 같은 c에서 거래일이 [d + 1일, {@link #impactEnd}(d)]인 적격 거래. 영향 키는 payload
 * {@code affected}(변경 전·후, 환불 원거래, 분류 변경)와 ②의 행에서 모은다. 같은 날의 다른 거래는 기준 분포에 들어가지
 * 않으므로(같은 날 제외) 영향 범위에 넣지 않는다.
 */
@Component
public class AnomalyInputReader {

    /** 판정 대상·기준 분포 적격 조건. {@code deleted_at}은 CHECK상 {@code is_excluded}에 포함되지만 방어적으로 함께 건다 */
    static final String ELIGIBLE = "t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE "
            + "AND t.deleted_at IS NULL AND t.expense_type = 'VARIABLE'";
    static final int BASELINE_MONTHS = 12;
    private static final String COLUMNS = """
            t.id, t.version, t.transacted_on, t.category, t.amount_krw, t.is_anomaly, t.anomaly_reason, t.anomaly_score,
            t.import_id""";
    static final Set<String> TRIGGERS = Set.of("CLASSIFIED", "USER_OVERRIDE", "MANUAL_DELETED");
    private static final Set<String> SOURCE_TRIGGERS = Set.of("CSV_IMPORTED", "MANUAL_CREATED", "MANUAL_UPDATED",
            "MANUAL_DELETED");

    /** 페이로드가 계약과 다르다 (고정 규칙 문구만 담는다. 받은 값은 넣지 않는다) */
    public static final class InvalidPayloadException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidPayloadException(String rule) {
            super(rule);
        }
    }

    /** 카테고리 하나의 날짜 구간 [from, to] (양 끝 포함) */
    record Interval(LocalDate from, LocalDate to) {
    }

    /** 대상과 pool(대상 창들의 합집합 안의 적격 행, 대상 포함) */
    record Selection(List<Row> targets, List<Row> pool) {
    }

    private static final RowMapper<Row> ROW = (rs, n) -> new Row(rs.getLong("id"), rs.getLong("version"),
            rs.getObject("transacted_on", LocalDate.class), rs.getString("category"), rs.getLong("amount_krw"),
            rs.getBoolean("is_anomaly"), rs.getString("anomaly_reason"), rs.getBigDecimal("anomaly_score"),
            (Long) rs.getObject("import_id"));

    private final JdbcTemplate jdbc;

    public AnomalyInputReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ================================================================== 날짜 규칙 (Python app/domain/dates.py와 같음)

    /** months개월 전 같은 날, 그 달에 같은 날이 없으면 말일 (P4 A5, Python {@code minus_months}) */
    static LocalDate minusMonths(LocalDate day, int months) {
        YearMonth ym = YearMonth.from(day).minusMonths(months);
        return ym.atDay(Math.min(day.getDayOfMonth(), ym.lengthOfMonth()));
    }

    /** 대상 X의 기준 분포 시작일 minus12(X). 끝은 X − 1일 */
    static LocalDate windowStart(LocalDate x) {
        return minusMonths(x, BASELINE_MONTHS);
    }

    /**
     * 날짜 d의 변경이 기준 분포에 들어가는 마지막 대상일 upper(d) (P5 K12). d가 월말이면 12개월 뒤 달의 말일, 아니면 d + 12개월.
     * minus12(X) ≤ d ⇔ X ≤ upper(d) 이다(예: 2019-02-28 → 2020-02-29, 2020-02-29 → 2021-02-28).
     */
    static LocalDate impactEnd(LocalDate d) {
        YearMonth later = YearMonth.from(d).plusMonths(BASELINE_MONTHS);
        return d.getDayOfMonth() == d.lengthOfMonth() ? later.atEndOfMonth() : later.atDay(d.getDayOfMonth());
    }

    /** 겹치거나 맞닿은 구간을 합친다 (입력 순서 무관). 떨어진 구간은 그대로 따로 둔다 */
    static List<Interval> merge(Collection<Interval> intervals) {
        List<Interval> sorted = new ArrayList<>(intervals);
        sorted.removeIf(i -> i.from().isAfter(i.to()));
        sorted.sort(Comparator.comparing(Interval::from).thenComparing(Interval::to));
        List<Interval> out = new ArrayList<>();
        for (Interval i : sorted) {
            if (!out.isEmpty() && !i.from().isAfter(out.getLast().to().plusDays(1))) {
                Interval last = out.removeLast();
                out.add(new Interval(last.from(), i.to().isAfter(last.to()) ? i.to() : last.to()));
            } else {
                out.add(i);
            }
        }
        return out;
    }

    /** 영향 키 → 카테고리별 재판정 구간 [d + 1, upper(d)]의 합집합 */
    static Map<String, List<Interval>> impactIntervals(Collection<Key> keys) {
        Map<String, List<Interval>> raw = new TreeMap<>();
        for (Key k : keys) {
            raw.computeIfAbsent(k.category(), c -> new ArrayList<>())
                    .add(new Interval(k.date().plusDays(1), impactEnd(k.date())));
        }
        Map<String, List<Interval>> out = new TreeMap<>();
        raw.forEach((c, list) -> out.put(c, merge(list)));
        return out;
    }

    // ================================================================== 페이로드

    record Parsed(Source source) {
    }

    Parsed parse(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw new InvalidPayloadException("payload must be an object");
        }
        JsonNode trig = payload.get("trigger");
        if (trig == null || !trig.isString() || !TRIGGERS.contains(trig.asString())) {
            throw new InvalidPayloadException("trigger is not supported");
        }
        String trigger = trig.asString();
        List<Long> ids = longs(payload, "transaction_ids");
        List<Key> affected = affected(payload);
        String sourceTrigger = trigger;
        String sourceEventId = null;
        Long importId = null;
        Long classifiedLedger = null;
        Map<String, Object> csv = new LinkedHashMap<>();
        if ("CLASSIFIED".equals(trigger)) {
            JsonNode st = payload.get("source_trigger");
            if (st == null || !st.isString() || !SOURCE_TRIGGERS.contains(st.asString())) {
                throw new InvalidPayloadException("source_trigger is not supported");
            }
            sourceTrigger = st.asString();
            JsonNode se = payload.get("source_event_id");
            if (se == null || !se.isString()) {
                throw new InvalidPayloadException("source_event_id must be a UUID string");
            }
            try {
                sourceEventId = UUID.fromString(se.asString()).toString();
            } catch (IllegalArgumentException e) {
                throw new InvalidPayloadException("source_event_id must be a UUID string");
            }
            boolean isCsv = "CSV_IMPORTED".equals(sourceTrigger);
            JsonNode imp = payload.get("import_id");
            if (isCsv || imp != null) {
                if (!isCsv) {
                    throw new InvalidPayloadException("import_id is only for CSV_IMPORTED");
                }
                if (imp == null || !imp.isIntegralNumber() || !imp.canConvertToLong() || imp.longValue() < 1) {
                    throw new InvalidPayloadException("import_id must be a positive integer");
                }
                importId = imp.longValue();
                copyIf(payload, csv, "inserted_count", JsonNode::isIntegralNumber);
                copyIf(payload, csv, "coverage_expanded", JsonNode::isBoolean);
                copyIf(payload, csv, "period_start", AnomalyInputReader::isDate);
                copyIf(payload, csv, "period_end", AnomalyInputReader::isDate);
            }
            JsonNode cl = payload.get("classified_ledger_version");
            if (cl != null) {
                if (!cl.isIntegralNumber() || !cl.canConvertToLong() || cl.longValue() < 0) {
                    throw new InvalidPayloadException("classified_ledger_version must be a non-negative integer");
                }
                classifiedLedger = cl.longValue();
            }
        }
        return new Parsed(new Source(trigger, sourceTrigger, sourceEventId, ids, affected, importId, csv,
                classifiedLedger));
    }

    private static boolean isDate(JsonNode v) {
        if (!v.isString()) {
            return false;
        }
        try {
            LocalDate.parse(v.asString());
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static List<Long> longs(JsonNode payload, String name) {
        JsonNode v = payload.get(name);
        if (v == null || !v.isArray()) {
            throw new InvalidPayloadException(name + " must be an array");
        }
        Set<Long> out = new LinkedHashSet<>();
        for (JsonNode e : v) {
            if (e == null || !e.isIntegralNumber() || !e.canConvertToLong() || e.longValue() < 1) {
                throw new InvalidPayloadException(name + "[] must be positive integers");
            }
            out.add(e.longValue());
        }
        return List.copyOf(out);
    }

    private static List<Key> affected(JsonNode payload) {
        JsonNode v = payload.get("affected");
        if (v == null || !v.isArray()) {
            throw new InvalidPayloadException("affected must be an array");
        }
        Set<Key> out = new LinkedHashSet<>();
        for (JsonNode e : v) {
            JsonNode c = e == null || !e.isObject() ? null : e.get("category");
            if (c == null || !c.isString() || c.asString().isEmpty()) {
                throw new InvalidPayloadException("affected[].category must be a non-empty string");
            }
            JsonNode d = e.get("date");
            if (d == null || !isDate(d)) {
                throw new InvalidPayloadException("affected[].date must be a YYYY-MM-DD string");
            }
            out.add(new Key(c.asString(), LocalDate.parse(d.asString())));
        }
        return List.copyOf(out);
    }

    private static void copyIf(JsonNode payload, Map<String, Object> out, String name, Predicate<JsonNode> type) {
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

    Selection select(long userId, Source src) {
        Map<Long, Row> targets = new TreeMap<>();
        Set<Key> keys = new LinkedHashSet<>(src.affected());
        if (!src.transactionIds().isEmpty()) {
            // 지금 적격인 것만 (삭제·환불 원거래·비VARIABLE은 대상이 아니다. 그 판정 해제는 원장 변경이 이미 했다)
            for (Row r : query("t.id = ANY(?)", userId, new ArrayParam("bigint", src.transactionIds().toArray()))) {
                targets.put(r.id(), r);
            }
        }
        if (src.importId() != null) {
            for (Row r : query("t.import_id = ?", userId, src.importId())) {   // 그 import가 실제로 넣은 적격 행
                targets.put(r.id(), r);
                keys.add(new Key(r.category(), r.transactedOn()));
            }
        }
        Map<String, List<Interval>> impact = impactIntervals(keys);
        for (Row r : queryIntervals(userId, impact)) {
            targets.put(r.id(), r);
        }
        if (targets.isEmpty()) {
            return new Selection(List.of(), List.of());
        }
        // pool: 대상마다 기준 분포 창 [minus12(X), X − 1]을 만들고 카테고리별로 합친 구간 안의 적격 행 (떨어진 구간 사이는 읽지 않는다)
        Map<String, List<Interval>> windows = new TreeMap<>();
        for (Row t : targets.values()) {
            windows.computeIfAbsent(t.category(), c -> new ArrayList<>())
                    .add(new Interval(windowStart(t.transactedOn()), t.transactedOn().minusDays(1)));
        }
        Map<String, List<Interval>> merged = new TreeMap<>();
        windows.forEach((c, list) -> merged.put(c, merge(list)));
        Map<Long, Row> pool = new TreeMap<>();
        for (Row r : queryIntervals(userId, merged)) {
            pool.put(r.id(), r);
        }
        targets.values().forEach(t -> pool.put(t.id(), t));   // 대상끼리도 서로의 기준 분포가 된다
        return new Selection(List.copyOf(targets.values()), List.copyOf(pool.values()));
    }

    // ================================================================== SQL

    private record ArrayParam(String type, Object[] values) {
    }

    private List<Row> query(String condition, long userId, Object... params) {
        String sql = "SELECT " + COLUMNS + " FROM transactions t WHERE t.user_id = ? AND " + ELIGIBLE + " AND "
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

    /** 카테고리별 구간 목록 안의 적격 행 (구간 수와 관계없이 쿼리 1회, idx_tx_user_category_date) */
    private List<Row> queryIntervals(long userId, Map<String, List<Interval>> intervals) {
        List<String> cats = new ArrayList<>();
        List<Date> froms = new ArrayList<>();
        List<Date> tos = new ArrayList<>();
        intervals.forEach((c, list) -> list.forEach(i -> {
            cats.add(c);
            froms.add(Date.valueOf(i.from()));
            tos.add(Date.valueOf(i.to()));
        }));
        if (cats.isEmpty()) {
            return List.of();
        }
        String sql = "SELECT DISTINCT " + COLUMNS + " FROM transactions t "
                + "JOIN unnest(?::text[], ?::date[], ?::date[]) AS r(category, from_d, to_d) "
                + "ON t.category = r.category AND t.transacted_on BETWEEN r.from_d AND r.to_d "
                + "WHERE t.user_id = ? AND " + ELIGIBLE + " ORDER BY t.id";
        return jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(sql);
            ps.setArray(1, con.createArrayOf("text", cats.toArray()));
            ps.setArray(2, con.createArrayOf("date", froms.toArray()));
            ps.setArray(3, con.createArrayOf("date", tos.toArray()));
            ps.setLong(4, userId);
            return ps;
        }, ROW);
    }

    /** prepare 시점의 원장·판정 버전 (같은 스냅샷) */
    long[] versions(long userId) {
        List<long[]> v = jdbc.query("SELECT ledger_version, analysis_version FROM users WHERE id = ?",
                (rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)}, userId);
        if (v.isEmpty()) {
            throw new IllegalStateException("user missing");
        }
        return v.getFirst();
    }
}
