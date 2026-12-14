package com.soloproject.backend.analysis.forecast;

import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.profile.domain.PayCycle;
import com.soloproject.backend.profile.domain.WorkDays;

import tools.jackson.databind.JsonNode;

/**
 * FORECAST 입력 읽기 (P5 5-6, SPEC §3.B). relay가 연 읽기 전용 REPEATABLE READ 트랜잭션 안에서만 부른다(한 스냅샷).
 * <p>
 * <b>입력 거래</b>({@link #ELIGIBLE}): 지출·일반 거래·집계 포함(카드대금·삭제·취소 행·환불 매칭 원거래 제외)·
 * {@code FIXED}/{@code VARIABLE}/{@code UNCLASSIFIED}·기준 기간 안. 이상 지출도 보낸다(Python이 평균에서 빼고
 * {@code anomaly_total}과 미분류 비율 분모에 쓴다). 수입은 {@code expense_type}이 NULL이라 빠진다. 금액 0원은 DB CHECK(&gt; 0)로 없다.
 */
@Component
public class ForecastInputReader {

    static final String ELIGIBLE = "t.tx_type = 'EXPENSE' AND t.entry_kind = 'NORMAL' AND t.is_excluded = FALSE "
            + "AND t.deleted_at IS NULL AND t.expense_type IN ('FIXED', 'VARIABLE', 'UNCLASSIFIED')";
    static final Set<String> TRIGGERS = Set.of("PROFILE_CREATED", "PROFILE_UPDATED", "ANOMALY_CHECKED", "SAFETY_BATCH");
    /** SAFETY_BATCH 사유 (P5 5-8 M8): 안전 배치 5종 + 복구 확인용 후속 요청 */
    static final Set<String> SAFETY_REASONS = Set.of("SNAPSHOT_MISSING", "SNAPSHOT_INVALID", "VERSION_MISMATCH",
            "AS_OF_CHANGED", "SNAPSHOT_AGED", "RECOVERY_CONFIRMATION");
    private static final Set<String> SOURCE_TRIGGERS = Set.of("CSV_IMPORTED", "MANUAL_CREATED", "MANUAL_UPDATED",
            "MANUAL_DELETED", "USER_OVERRIDE");
    /** JSON 크기 추정: 거래 한 건의 키·숫자·날짜 (설명 두 개 제외) */
    static final int ROW_OVERHEAD_BYTES = 220;
    static final int REQUEST_OVERHEAD_BYTES = 400;

    /** 페이로드가 계약과 다르다 (고정 규칙 문구만, 받은 값은 넣지 않는다) */
    public static final class InvalidPayloadException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidPayloadException(String rule) {
            super(rule);
        }
    }

    private final JdbcTemplate jdbc;
    private final LedgerQueries ledger;

    public ForecastInputReader(JdbcTemplate jdbc, LedgerQueries ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    // ================================================================== 페이로드 (F1)

    ForecastInput.Source parse(JsonNode p) {
        if (p == null || !p.isObject()) {
            throw new InvalidPayloadException("payload must be an object");
        }
        JsonNode t = p.get("trigger");
        if (t == null || !t.isString() || !TRIGGERS.contains(t.asString())) {
            throw new InvalidPayloadException("trigger is not supported");
        }
        String trigger = t.asString();
        Map<String, Object> diag = new LinkedHashMap<>();
        if ("SAFETY_BATCH".equals(trigger)) {
            return safetyBatch(p, diag);
        }
        if (!"ANOMALY_CHECKED".equals(trigger)) {
            diag.put("profile_version", nonNegative(p, "profile_version", true));
            return new ForecastInput.Source(trigger, trigger, null, diag);
        }
        JsonNode st = p.get("source_trigger");
        if (st == null || !st.isString() || !SOURCE_TRIGGERS.contains(st.asString())) {
            throw new InvalidPayloadException("source_trigger is not supported");
        }
        JsonNode se = p.get("source_event_id");
        String sourceEventId;
        try {
            if (se == null || !se.isString()) {
                throw new IllegalArgumentException();
            }
            sourceEventId = UUID.fromString(se.asString()).toString();
        } catch (IllegalArgumentException e) {
            throw new InvalidPayloadException("source_event_id must be a UUID string");
        }
        for (String k : List.of("analyzed_ledger_version", "analysis_version_after", "changed_count")) {
            diag.put(k, nonNegative(p, k, true));
        }
        boolean csv = "CSV_IMPORTED".equals(st.asString());
        JsonNode imp = p.get("import_id");
        if (csv != (imp != null)) {
            throw new InvalidPayloadException("import_id is required exactly for CSV_IMPORTED");
        }
        if (imp != null) {
            if (!imp.isIntegralNumber() || !imp.canConvertToLong() || imp.longValue() < 1) {
                throw new InvalidPayloadException("import_id must be a positive integer");
            }
            diag.put("import_id", imp.longValue());
        }
        JsonNode cov = p.get("coverage_expanded");
        if (cov != null) {
            if (!cov.isBoolean()) {
                throw new InvalidPayloadException("coverage_expanded must be a boolean");
            }
            diag.put("coverage_expanded", cov.booleanValue());
        }
        for (String k : List.of("period_start", "period_end")) {
            JsonNode d = p.get(k);
            if (d != null) {
                if (!d.isString()) {
                    throw new InvalidPayloadException(k + " must be a YYYY-MM-DD string");
                }
                try {
                    diag.put(k, LocalDate.parse(d.asString()).toString());
                } catch (DateTimeParseException e) {
                    throw new InvalidPayloadException(k + " must be a YYYY-MM-DD string");
                }
            }
        }
        return new ForecastInput.Source(trigger, st.asString(), sourceEventId, diag);
    }

    /**
     * SAFETY_BATCH (P5 5-8 M8): 필수 {@code reason}·{@code target_month}(YYYY-MM)·{@code as_of_date}(YYYY-MM-DD, 대상 월 안)·
     * 진단용 세 버전(0 이상). 처리 조건은 다른 trigger와 같이 prepare 때 읽은 현재 값이며 payload 버전을 쓰지 않는다.
     */
    private static ForecastInput.Source safetyBatch(JsonNode p, Map<String, Object> diag) {
        JsonNode reason = p.get("reason");
        if (reason == null || !reason.isString() || !SAFETY_REASONS.contains(reason.asString())) {
            throw new InvalidPayloadException("reason is not supported");
        }
        JsonNode month = p.get("target_month");
        JsonNode asOf = p.get("as_of_date");
        if (month == null || !month.isString() || asOf == null || !asOf.isString()) {
            throw new InvalidPayloadException("target_month and as_of_date are required strings");
        }
        try {
            java.time.YearMonth m = java.time.YearMonth.parse(month.asString());
            LocalDate d = LocalDate.parse(asOf.asString());
            if (!java.time.YearMonth.from(d).equals(m) || !m.toString().equals(month.asString())) {
                throw new InvalidPayloadException("as_of_date must be in target_month");
            }
            diag.put("target_month", m.toString());
            diag.put("as_of_date", d.toString());
        } catch (DateTimeParseException e) {
            throw new InvalidPayloadException("target_month must be YYYY-MM and as_of_date YYYY-MM-DD");
        }
        diag.put("reason", reason.asString());
        for (String k : List.of("ledger_version", "analysis_version", "profile_version")) {
            diag.put(k, nonNegative(p, k, true));
        }
        return new ForecastInput.Source("SAFETY_BATCH", "SAFETY_BATCH", null, diag);
    }

    private static long nonNegative(JsonNode p, String name, boolean required) {
        JsonNode v = p.get(name);
        if (v == null && !required) {
            return -1;
        }
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong() || v.longValue() < 0) {
            throw new InvalidPayloadException(name + " must be a non-negative integer");
        }
        return v.longValue();
    }

    // ================================================================== 스냅샷 읽기

    /** prepare 시점의 원장·판정 버전 */
    long[] versions(long userId) {
        List<long[]> v = jdbc.query("SELECT ledger_version, analysis_version FROM users WHERE id = ?",
                (rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)}, userId);
        if (v.isEmpty()) {
            throw new IllegalStateException("user missing");
        }
        return v.getFirst();
    }

    /** 프로필 (없으면 null). {@code lock}이면 {@code FOR SHARE}(잠금 순서 ②, apply에서만) */
    ForecastInput.Profile profile(long userId, boolean lock) {
        List<ForecastInput.Profile> p = jdbc.query("""
                SELECT version, balance_as_of, pay_cycle, pay_amount, target_savings, work_days, expected_monthly_income
                  FROM financial_profiles
                 WHERE user_id = ?""" + (lock ? " FOR SHARE" : ""),
                (rs, n) -> new ForecastInput.Profile(rs.getLong(1), rs.getObject(2, LocalDate.class),
                        PayCycle.fromDatabase(rs.getString(3)), rs.getLong(4), rs.getLong(5),
                        WorkDays.fromDatabase(rs.getObject(6, Integer.class)), rs.getObject(7, Long.class)), userId);
        return p.isEmpty() ? null : p.getFirst();
    }

    int observedDays(long userId, ForecastInput.Period basis) {
        return ledger.observedDays(userId, basis.basisStart(), basis.basisEnd());
    }

    /** 읽기 전 크기 추정 [건수, 추정 JSON 바이트] (거래를 메모리에 올리기 전에 과대 입력을 막는다) */
    long[] estimate(long userId, ForecastInput.Period basis) {
        return jdbc.queryForObject("SELECT count(*), COALESCE(sum(octet_length(t.description) "
                + "+ octet_length(t.normalized_description)), 0) FROM transactions t WHERE t.user_id = ? AND " + ELIGIBLE
                + " AND t.transacted_on BETWEEN ? AND ?", (rs, n) -> {
                    long count = rs.getLong(1);
                    return new long[] {count, rs.getLong(2) + count * ROW_OVERHEAD_BYTES + REQUEST_OVERHEAD_BYTES};
                }, userId, Date.valueOf(basis.basisStart()), Date.valueOf(basis.basisEnd()));
    }

    List<ForecastRequest.Transaction> transactions(long userId, ForecastInput.Period basis) {
        return jdbc.query("SELECT t.id, t.transacted_on, t.normalized_description, t.description, t.amount_krw, "
                + "t.expense_type, t.billing_day, t.is_anomaly FROM transactions t WHERE t.user_id = ? AND " + ELIGIBLE
                + " AND t.transacted_on BETWEEN ? AND ? ORDER BY t.id", (rs, n) -> {
                    int bd = rs.getInt(7);
                    Integer billingDay = rs.wasNull() ? null : bd;
                    return new ForecastRequest.Transaction(rs.getLong(1), rs.getObject(2, LocalDate.class),
                            rs.getString(3), rs.getString(4), rs.getLong(5), rs.getString(6), billingDay,
                            rs.getBoolean(8));
                }, userId, Date.valueOf(basis.basisStart()), Date.valueOf(basis.basisEnd()));
    }
}
