package com.soloproject.backend.analytics.client;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.soloproject.backend.analytics.client.dto.AnalyticsErrorResponse;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionResponse;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;
import com.soloproject.backend.analytics.client.dto.ClassificationResponse;
import com.soloproject.backend.analytics.client.dto.ForecastRequest;
import com.soloproject.backend.analytics.client.dto.ForecastResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/**
 * 응답 계약 검증 공통부 (API §7, Python {@code app/schemas/*.py}의 응답 모델, P5 5-2).
 * <p>
 * JSON 트리를 직접 읽어 타입을 엄격하게 확인한다: 정수 자리에 실수·문자열을 받지 않고, 소수 값은 10진수 문자열만 받으며
 * double을 거치지 않는다. 값이 null일 수 있는 필드도 <b>있어야 한다</b>(Python은 null을 생략하지 않는다, API §1.2).
 * 그래서 "필드 없음"과 "명시적 null"을 구분한다. Python 응답 모델에 없는 필드는 무시한다(계약에 없는 제한을 더하지 않음).
 * <p>
 * 요청과 대조하는 것: 버전 값, 거래 ID 집합(중복·누락·요청하지 않은 ID), 대상 거래별 version, 기준일·대상 월, 관측 일수.
 * 위반 메시지에는 필드 경로와 규칙만 넣고 값(거래 설명 등)은 넣지 않는다.
 */
public final class AnalyticsResponseParser {

    private static final Pattern DECIMAL = Pattern.compile("^-?\\d+\\.\\d+$");
    private static final Pattern TARGET_MONTH = Pattern.compile("^\\d{4}-\\d{2}$");
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);
    /** Python AmountKrw 상한 (API §1.2) */
    private static final BigInteger MAX_AMOUNT_KRW = BigInteger.valueOf(999_999_999_999L);
    /** anomaly_score 저장 컬럼 NUMERIC(18,3)의 정수부 자릿수 (V3) */
    private static final int SCORE_MAX_INTEGER_DIGITS = 15;
    private static final BigDecimal Z_THRESHOLD = new BigDecimal("2.500");

    private final ObjectReader reader;

    public AnalyticsResponseParser(JsonMapper jsonMapper) {
        this.reader = jsonMapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }

    // ================================================================== 성공 응답

    public ClassificationResponse classification(ClassificationRequest request, byte[] body, Context ctx) {
        JsonNode root = object(readJson(body, ctx), "$", ctx);
        String analyticsVersion = analyticsVersion(root, ctx);
        long ledgerVersion = requireLong(root, "ledger_version", "$", 0, ctx);
        if (ledgerVersion != request.ledgerVersion()) {
            throw ctx.violation("$.ledger_version must equal the request value");
        }
        Map<Long, ClassificationRequest.Target> expected = new HashMap<>();
        Set<Long> overridden = new HashSet<>();
        for (ClassificationRequest.Target t : request.targets()) {
            if (t.isUserOverridden()) {
                overridden.add(t.transactionId());
            } else {
                expected.put(t.transactionId(), t);
            }
        }
        List<ClassificationResponse.Result> results = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        JsonNode items = requireArray(root, "results", "$", ctx);
        for (int i = 0; i < items.size(); i++) {
            String p = "$.results[" + i + "]";
            JsonNode item = object(items.get(i), p, ctx);
            long id = requireLong(item, "transaction_id", p, 1, ctx);
            long version = requireLong(item, "version", p, 0, ctx);
            String type = requireEnum(item, "expense_type", p, Set.of("FIXED", "VARIABLE"), ctx);
            String reason = requireEnum(item, "classification_reason", p,
                    Set.of("CATEGORY_RULE", "RECURRING_PATTERN", "DEFAULT"), ctx);
            Integer billingDay = nullableInt(item, "billing_day", p, 1, 31, ctx);
            if (!seen.add(id)) {
                throw ctx.violation(p + ".transaction_id is duplicated");
            }
            if (overridden.contains(id)) {
                throw ctx.violation(p + ".transaction_id is a user-overridden target and must not be returned");
            }
            ClassificationRequest.Target target = expected.get(id);
            if (target == null) {
                throw ctx.violation(p + ".transaction_id was not requested");
            }
            if (version != target.version()) {
                throw ctx.violation(p + ".version must equal the requested target version");
            }
            boolean fixed = "FIXED".equals(type);
            if (fixed != !"DEFAULT".equals(reason)) {
                throw ctx.violation(p + ".classification_reason does not match expense_type");
            }
            if (fixed != (billingDay != null)) {
                throw ctx.violation(p + ".billing_day must be present only for FIXED");
            }
            results.add(new ClassificationResponse.Result(id, version, type, reason, billingDay));
        }
        if (!seen.equals(expected.keySet())) {
            throw ctx.violation("$.results is missing requested targets");
        }
        return new ClassificationResponse(analyticsVersion, ledgerVersion, results);
    }

    public AnomalyDetectionResponse anomaly(AnomalyDetectionRequest request, byte[] body, Context ctx) {
        JsonNode root = object(readJson(body, ctx), "$", ctx);
        String analyticsVersion = analyticsVersion(root, ctx);
        long ledgerVersion = requireLong(root, "ledger_version", "$", 0, ctx);
        if (ledgerVersion != request.ledgerVersion()) {
            throw ctx.violation("$.ledger_version must equal the request value");
        }
        Map<Long, AnomalyDetectionRequest.Target> expected = new HashMap<>();
        request.targets().forEach(t -> expected.put(t.transactionId(), t));
        List<AnomalyDetectionResponse.Result> results = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        JsonNode items = requireArray(root, "results", "$", ctx);
        for (int i = 0; i < items.size(); i++) {
            String p = "$.results[" + i + "]";
            JsonNode item = object(items.get(i), p, ctx);
            long id = requireLong(item, "transaction_id", p, 1, ctx);
            long version = requireLong(item, "version", p, 0, ctx);
            boolean anomaly = requireBoolean(item, "is_anomaly", p, ctx);
            String reason = nullableEnum(item, "anomaly_reason", p,
                    Set.of("Z_SCORE", "INSUFFICIENT_SAMPLES", "ZERO_VARIANCE"), ctx);
            BigDecimal score = nullableDecimal(item, "anomaly_score", p, 3, true, ctx);
            int sampleSize = requireInt(item, "sample_size", p, 0, ctx);
            BigDecimal mean = nullableDecimal(item, "sample_mean", p, 2, true, ctx);
            BigDecimal std = nullableDecimal(item, "sample_std", p, 2, false, ctx);
            if (!seen.add(id)) {
                throw ctx.violation(p + ".transaction_id is duplicated");
            }
            AnomalyDetectionRequest.Target target = expected.get(id);
            if (target == null) {
                throw ctx.violation(p + ".transaction_id was not requested");
            }
            if (version != target.version()) {
                throw ctx.violation(p + ".version must equal the requested target version");
            }
            checkAnomalyConsistency(p, anomaly, reason, score, mean, std, ctx);
            results.add(new AnomalyDetectionResponse.Result(id, version, anomaly, reason, score, sampleSize, mean, std));
        }
        if (!seen.equals(expected.keySet())) {
            throw ctx.violation("$.results is missing requested targets");
        }
        return new AnomalyDetectionResponse(analyticsVersion, ledgerVersion, results);
    }

    /** SPEC §3.C·P4 결정 A3: 판정·사유·점수의 조합 */
    private static void checkAnomalyConsistency(String p, boolean anomaly, String reason, BigDecimal score,
                                                BigDecimal mean, BigDecimal std, Context ctx) {
        if (anomaly != "Z_SCORE".equals(reason)) {
            throw ctx.violation(p + ".anomaly_reason must be Z_SCORE exactly when is_anomaly is true");
        }
        boolean judged = reason == null || "Z_SCORE".equals(reason);
        if (judged != (score != null)) {
            throw ctx.violation(p + ".anomaly_score must be present only when a z-score was computed");
        }
        if (anomaly && score.compareTo(Z_THRESHOLD) < 0) {
            throw ctx.violation(p + ".anomaly_score must be at least 2.500 for an anomaly");
        }
        if (score != null && score.precision() - score.scale() > SCORE_MAX_INTEGER_DIGITS) {
            throw ctx.violation(p + ".anomaly_score exceeds 15 integer digits");
        }
        boolean insufficient = "INSUFFICIENT_SAMPLES".equals(reason);
        if (insufficient == (mean != null) || insufficient == (std != null)) {
            throw ctx.violation(p + ".sample_mean/sample_std must be null only for INSUFFICIENT_SAMPLES");
        }
        if ("ZERO_VARIANCE".equals(reason) && std.signum() != 0) {
            throw ctx.violation(p + ".sample_std must be 0 for ZERO_VARIANCE");
        }
    }

    public ForecastResponse forecast(ForecastRequest request, byte[] body, Context ctx) {
        JsonNode root = object(readJson(body, ctx), "$", ctx);
        String analyticsVersion = analyticsVersion(root, ctx);
        long ledgerVersion = requireLong(root, "ledger_version", "$", 0, ctx);
        long analysisVersion = requireLong(root, "analysis_version", "$", 0, ctx);
        long profileVersion = requireLong(root, "profile_version", "$", 0, ctx);
        if (ledgerVersion != request.ledgerVersion() || analysisVersion != request.analysisVersion()
                || profileVersion != request.profileVersion()) {
            throw ctx.violation("$.ledger_version/analysis_version/profile_version must equal the request values");
        }
        LocalDate asOfDate = requireDate(root, "as_of_date", "$", ctx);
        if (!asOfDate.equals(request.asOfDate())) {
            throw ctx.violation("$.as_of_date must equal the request value");
        }
        String targetMonth = requireString(root, "target_month", "$", ctx);
        String expectedMonth = String.format("%04d-%02d", request.asOfDate().getYear(), request.asOfDate().getMonthValue());
        if (!TARGET_MONTH.matcher(targetMonth).matches() || !targetMonth.equals(expectedMonth)) {
            throw ctx.violation("$.target_month must be the YYYY-MM month of as_of_date");
        }
        BigInteger predicted = requireBigInteger(root, "predicted_monthly_expense", "$", ctx);
        BigInteger longTerm = requireBigInteger(root, "long_term_monthly_expense", "$", ctx);
        BigInteger fixedTotal = requireBigInteger(root, "fixed_monthly_total", "$", ctx);
        BigDecimal dailyAverage = requireDecimal(root, "variable_daily_average", "$", 2, false, ctx);
        List<ForecastResponse.FixedScheduleItem> schedule = new ArrayList<>();
        JsonNode items = requireArray(root, "fixed_schedule", "$", ctx);
        for (int i = 0; i < items.size(); i++) {
            String p = "$.fixed_schedule[" + i + "]";
            JsonNode item = object(items.get(i), p, ctx);
            String name = requireString(item, "name", p, ctx);
            if (name.isEmpty()) {
                throw ctx.violation(p + ".name must not be empty");
            }
            BigInteger amount = requireBigInteger(item, "amount", p, ctx);
            if (amount.signum() <= 0 || amount.compareTo(MAX_AMOUNT_KRW) > 0) {
                throw ctx.violation(p + ".amount must be between 1 and 999999999999");
            }
            int billingDay = requireInt(item, "billing_day", p, 1, ctx);
            if (billingDay > 31) {
                throw ctx.violation(p + ".billing_day must be between 1 and 31");
            }
            schedule.add(new ForecastResponse.FixedScheduleItem(name, amount, billingDay));
        }
        BigInteger anomalyTotal = requireBigInteger(root, "anomaly_total", "$", ctx);
        int observedDays = requireInt(root, "observed_days", "$", 0, ctx);
        if (observedDays != request.observedDays()) {
            throw ctx.violation("$.observed_days must equal the request value");
        }
        BigDecimal coverage = requireDecimal(root, "coverage_ratio", "$", 2, false, ctx);
        boolean lowConfidence = requireBoolean(root, "low_confidence", "$", ctx);
        return new ForecastResponse(analyticsVersion, ledgerVersion, analysisVersion, profileVersion, asOfDate,
                targetMonth, predicted, longTerm, fixedTotal, dailyAverage, schedule, anomalyTotal, observedDays,
                coverage, lowConfidence);
    }

    // ================================================================== 오류 응답

    /**
     * 공통 오류 형식을 읽는다. JSON 객체가 아니거나 {@code code}(문자열)가 없거나 {@code errors}가 배열이 아니면 null.
     * 5xx 분류에는 쓰지 않는다(본문과 무관하게 일시적 장애).
     */
    public AnalyticsErrorResponse errorBody(byte[] body) {
        try {
            JsonNode root = body == null || body.length == 0 ? null : reader.readTree(body);
            if (root == null || !root.isObject() || !isText(root.get("code"))) {
                return null;
            }
            JsonNode errors = root.get("errors");
            List<AnalyticsErrorResponse.FieldError> fields = new ArrayList<>();
            if (errors != null && !errors.isNull()) {
                if (!errors.isArray()) {
                    return null;
                }
                for (JsonNode e : errors) {
                    fields.add(new AnalyticsErrorResponse.FieldError(textOrNull(e == null ? null : e.get("field")),
                            textOrNull(e == null ? null : e.get("reason"))));
                }
            }
            return new AnalyticsErrorResponse(root.get("code").asString(), textOrNull(root.get("message")),
                    textOrNull(root.get("timestamp")), textOrNull(root.get("trace_id")), fields);
        } catch (JacksonException e) {
            return null;
        }
    }

    // ================================================================== 필드 읽기 (엄격)

    private JsonNode readJson(byte[] body, Context ctx) {
        if (body == null || body.length == 0) {
            throw ctx.violation("response body is empty");
        }
        try {
            JsonNode root = reader.readTree(body);
            if (root == null || root.isMissingNode()) {
                throw ctx.violation("response body is empty");
            }
            return root;
        } catch (JacksonException e) {
            // 파서 예외 메시지에는 응답 본문 일부가 들어 있어 원인으로도 남기지 않는다 (AGENTS §5)
            throw ctx.violation("response body is not valid JSON (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static JsonNode object(JsonNode node, String path, Context ctx) {
        if (node == null || !node.isObject()) {
            throw ctx.violation(path + " must be an object");
        }
        return node;
    }

    private static JsonNode field(JsonNode obj, String name, String path, Context ctx) {
        JsonNode v = obj.get(name);
        if (v == null || v.isMissingNode()) {
            throw ctx.violation(path + "." + name + " is missing");
        }
        return v;
    }

    private static String analyticsVersion(JsonNode root, Context ctx) {
        String v = requireString(root, "analytics_version", "$", ctx);
        if (v.isBlank()) {
            throw ctx.violation("$.analytics_version must not be blank");
        }
        return v;
    }

    private static String requireString(JsonNode obj, String name, String path, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (!v.isString()) {
            throw ctx.violation(path + "." + name + " must be a string");
        }
        return v.asString();
    }

    private static String requireEnum(JsonNode obj, String name, String path, Set<String> allowed, Context ctx) {
        String v = requireString(obj, name, path, ctx);
        if (!allowed.contains(v)) {
            throw ctx.violation(path + "." + name + " has an unknown value");
        }
        return v;
    }

    private static String nullableEnum(JsonNode obj, String name, String path, Set<String> allowed, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (v.isNull()) {
            return null;
        }
        return requireEnum(obj, name, path, allowed, ctx);
    }

    private static boolean requireBoolean(JsonNode obj, String name, String path, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (!v.isBoolean()) {
            throw ctx.violation(path + "." + name + " must be a boolean");
        }
        return v.booleanValue();
    }

    private static BigInteger integer(JsonNode obj, String name, String path, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (!v.isIntegralNumber()) {
            throw ctx.violation(path + "." + name + " must be an integer");
        }
        return v.bigIntegerValue();
    }

    /** 0 이상 정수. 크기 제한 없음(long을 넘어도 그대로) */
    private static BigInteger requireBigInteger(JsonNode obj, String name, String path, Context ctx) {
        BigInteger v = integer(obj, name, path, ctx);
        if (v.signum() < 0) {
            throw ctx.violation(path + "." + name + " must not be negative");
        }
        return v;
    }

    private static long requireLong(JsonNode obj, String name, String path, long min, Context ctx) {
        BigInteger v = integer(obj, name, path, ctx);
        if (v.compareTo(BigInteger.valueOf(min)) < 0 || v.compareTo(LONG_MAX) > 0) {
            throw ctx.violation(path + "." + name + " is out of range");
        }
        return v.longValueExact();
    }

    private static int requireInt(JsonNode obj, String name, String path, int min, Context ctx) {
        BigInteger v = integer(obj, name, path, ctx);
        if (v.compareTo(BigInteger.valueOf(min)) < 0 || v.compareTo(INT_MAX) > 0) {
            throw ctx.violation(path + "." + name + " is out of range");
        }
        return v.intValueExact();
    }

    private static Integer nullableInt(JsonNode obj, String name, String path, int min, int max, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (v.isNull()) {
            return null;
        }
        int i = requireInt(obj, name, path, min, ctx);
        if (i > max) {
            throw ctx.violation(path + "." + name + " is out of range");
        }
        return i;
    }

    private static LocalDate requireDate(JsonNode obj, String name, String path, Context ctx) {
        String v = requireString(obj, name, path, ctx);
        try {
            if (!v.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
                throw new DateTimeParseException("format", v, 0);
            }
            return LocalDate.parse(v);
        } catch (DateTimeParseException e) {
            throw ctx.violation(path + "." + name + " must be a YYYY-MM-DD date");
        }
    }

    /** 10진수 문자열 → BigDecimal (double을 거치지 않음). scale은 P4 출력 규칙(A2·A3)의 소수 자릿수 */
    private static BigDecimal requireDecimal(JsonNode obj, String name, String path, int scale, boolean signed,
                                             Context ctx) {
        String v = requireString(obj, name, path, ctx);
        if (!DECIMAL.matcher(v).matches()) {
            throw ctx.violation(path + "." + name + " must be a decimal string");
        }
        BigDecimal d = new BigDecimal(v);
        if (d.scale() != scale) {
            throw ctx.violation(path + "." + name + " must have " + scale + " fraction digits");
        }
        if (!signed && v.startsWith("-")) {
            throw ctx.violation(path + "." + name + " must not be negative");
        }
        return d;
    }

    private static BigDecimal nullableDecimal(JsonNode obj, String name, String path, int scale, boolean signed,
                                              Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (v.isNull()) {
            return null;
        }
        return requireDecimal(obj, name, path, scale, signed, ctx);
    }

    private static JsonNode requireArray(JsonNode obj, String name, String path, Context ctx) {
        JsonNode v = field(obj, name, path, ctx);
        if (!v.isArray()) {
            throw ctx.violation(path + "." + name + " must be an array");
        }
        return v;
    }

    private static boolean isText(JsonNode n) {
        return n != null && n.isString();
    }

    private static String textOrNull(JsonNode n) {
        return isText(n) ? n.asString() : null;
    }

    /** 위반을 보고할 호출 정보 */
    public record Context(String endpoint, String requestId, Integer httpStatus) {

        AnalyticsException.ContractViolation violation(String rule) {
            return new AnalyticsException.ContractViolation(endpoint, requestId, httpStatus, rule, null);
        }
    }
}
