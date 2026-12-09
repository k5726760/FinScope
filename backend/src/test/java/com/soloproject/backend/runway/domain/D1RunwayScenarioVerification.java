package com.soloproject.backend.runway.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * D1 2019-10-01 데모 런웨이 시나리오 5개 옵트인 검증 (DATASET §7·§2.11·§2.12·§2.13, 2026-12-08 사용자 승인).
 *
 * <p><b>실행</b>: {@code .\gradlew.bat d1RunwayScenarioTest --offline} 전용이다. 기본 {@code test}·{@code unitTest}·
 * {@code integrationTest}·CI·verify에서는 제외된다(build.gradle). Spring 컨텍스트·DB·네트워크·서버를 쓰지 않는다.
 *
 * <p><b>입력</b>: 환경 변수 {@code D1_EVAL_RESULT} = 비공개 reimpl-2 평가 결과 JSON 경로(Git 제외). 없거나 잘못되면
 * 건너뛰지 않고 실패한다. 실제 D1 고정비 일정은 이 파일에서만 읽고 소스·fixture에 복사하지 않는다. 출력에는 집계값만 남긴다.
 *
 * <p><b>기대값</b>: 계산기 출력을 기대값으로 쓰지 않는다. 세 층으로 나눠 대조한다.
 * <ol>
 *   <li>DATASET §7 기록값(상태·날짜·일수·개월 수·순현금흐름)과 §2.11 현재 계약 기준 최저 잔액 잠정값 ↔ 독립 산식</li>
 *   <li>독립 산식 ↔ {@link RunwayCalculator#calculate} 실제 결과(모든 반환 필드, 월말 잔액 60개)</li>
 *   <li>날짜별 닫힌 식의 월말 잔액 ↔ 월 단위 점화식의 월말 잔액</li>
 * </ol>
 * 독립 산식({@link Oracle})은 SPEC §3.D 계약만 근거로 한다: 날짜 d의 급여 전 잔액 =
 * 시작 잔액 − (기준일부터 d까지 일수) × 일평균 − (시작일~d 고정비 합) + (시작일~d−1 지급 횟수) × 회당 급여.
 * 계산기의 일자 누적 반복·{@code PaySchedule.isPayday}·{@code PayCycle.monthlyIncome}·{@code display}를 쓰지 않는다.
 */
class D1RunwayScenarioVerification {

    static final String ENV = "D1_EVAL_RESULT";

    /** 승인된 비공개 입력 식별 정보 (DATASET §2.12). 일정 상세는 입력 파일에서만 읽는다 */
    static final Expected REAL = new Expected(
            "8f092d649b53ac41d5812b20b71ad2b76696e10c26495baed7d71d6d1c2d660a",
            "91e5bca3350d2d76b5029841552b11f42b31923903974c9305081321505cb362",
            "8a6c95ab4d5f76f1e7d8d7aa523cb28ecc6802990db0848fcc28e169478773fd",
            "eval-baseline-reimpl-2", "rules-v4.1", "d1-preprocess-v1", "eval-baseline-result-v1",
            "EVALUATION_RESULT_NOT_BASELINE", LocalDate.of(2019, 10, 1),
            92, 9, 1_969_874L, "28044.30", 2_839_248L, 2_823_473L);

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    // ===== 입력 계약 =====

    record Expected(String fileSha256, String reproducibleSha256, String sourceSha256, String toolVersion,
                    String rulesVersion, String preprocessVersion, String resultSchema, String resultKind,
                    LocalDate asOf, int observedDays, int fixedItemCount, long fixedMonthlyTotal,
                    String variableDailyAverage, long predictedMonthlyExpense, long longTermMonthlyExpense) {

        Expected withFileSha256(String v) {
            return new Expected(v, reproducibleSha256, sourceSha256, toolVersion, rulesVersion, preprocessVersion,
                    resultSchema, resultKind, asOf, observedDays, fixedItemCount, fixedMonthlyTotal,
                    variableDailyAverage, predictedMonthlyExpense, longTermMonthlyExpense);
        }

        Expected withReproducibleSha256(String v) {
            return new Expected(fileSha256, v, sourceSha256, toolVersion, rulesVersion, preprocessVersion,
                    resultSchema, resultKind, asOf, observedDays, fixedItemCount, fixedMonthlyTotal,
                    variableDailyAverage, predictedMonthlyExpense, longTermMonthlyExpense);
        }
    }

    /** 고정비 항목(금액, 결제일). 이름은 결과 JSON에 없다 */
    record Charge(long amount, int billingDay) {
    }

    record DemoInput(LocalDate asOf, int observedDays, long fixedMonthlyTotal, List<Charge> fixedSchedule,
                     BigDecimal variableDailyAverage, long predictedMonthlyExpense, long longTermMonthlyExpense) {
    }

    record Loaded(String fileName, String fileSha256, String recordedReproducibleSha256,
                  String recomputedReproducibleSha256, String toolVersion, String rulesVersion,
                  String preprocessVersion, String sourceSha256, DemoInput demo) {
    }

    /** 입력 파일을 검증하고 데모 입력을 돌려준다. 어떤 문제든 {@link IllegalStateException}(건너뛰지 않음) */
    static Loaded load(String pathValue, Expected e) {
        if (pathValue == null || pathValue.isBlank()) {
            throw reject("환경 변수 " + ENV + "가 없습니다. 비공개 reimpl-2 평가 결과 JSON 경로를 지정하세요(DATASET §2.13)");
        }
        Path path = Path.of(pathValue.trim());
        if (!Files.isRegularFile(path)) {
            throw reject("입력 파일이 없습니다: " + path.getFileName());
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException ex) {
            throw reject("입력 파일을 읽지 못했습니다: " + ex.getClass().getSimpleName());
        }
        String fileSha = sha256(bytes);
        if (!fileSha.equals(e.fileSha256())) {
            throw reject("파일 SHA-256 불일치: " + fileSha);
        }
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (RuntimeException ex) {
            throw reject("JSON 파싱 실패: " + ex.getClass().getSimpleName());
        }
        JsonNode repro = object(root, "reproducible");
        String recorded = text(root, "reproducible_sha256");
        if (!recorded.equals(e.reproducibleSha256())) {
            throw reject("기록된 reproducible_sha256 불일치: " + recorded);
        }
        String recomputed = sha256(canonicalJson(repro).getBytes(StandardCharsets.UTF_8));
        if (!recomputed.equals(recorded)) {
            throw reject("reproducible 정규 JSON 재계산 해시 불일치: " + recomputed);
        }
        expectText(root, "result_kind", e.resultKind());
        expectText(repro, "result_kind", e.resultKind());
        expectText(repro, "result_schema", e.resultSchema());
        expectText(repro, "tool_version", e.toolVersion());
        JsonNode rules = object(repro, "rules");
        expectText(rules, "analytics_version", e.rulesVersion());
        expectText(rules, "preprocess_version", e.preprocessVersion());
        expectText(object(repro, "input"), "sha256", e.sourceSha256());

        JsonNode demo = object(repro, "demo_forecast");
        LocalDate asOf;
        try {
            asOf = LocalDate.parse(text(demo, "as_of_date"));
        } catch (DateTimeParseException ex) {
            throw reject("demo_forecast.as_of_date 형식 오류");
        }
        expect("demo_forecast.as_of_date", asOf, e.asOf());
        expectText(demo, "status", "OK");
        JsonNode low = demo.get("low_confidence");
        if (low == null || !low.isBoolean() || low.booleanValue()) {
            throw reject("demo_forecast.low_confidence는 false(불리언)여야 합니다");
        }
        int observed = Math.toIntExact(integral(demo, "observed_days"));
        expect("demo_forecast.observed_days", observed, e.observedDays());
        long fixedTotal = integral(demo, "fixed_monthly_total");
        expect("demo_forecast.fixed_monthly_total", fixedTotal, e.fixedMonthlyTotal());
        int fixedCount = Math.toIntExact(integral(demo, "fixed_item_count"));
        expect("demo_forecast.fixed_item_count", fixedCount, e.fixedItemCount());
        JsonNode schedule = demo.get("fixed_schedule");
        if (schedule == null || !schedule.isArray()) {
            throw reject("필수 필드 없음 또는 배열 아님: demo_forecast.fixed_schedule");
        }
        List<Charge> charges = new ArrayList<>();
        int index = 0;
        for (JsonNode item : schedule) {
            String where = "demo_forecast.fixed_schedule[" + index++ + "]";
            if (!item.isObject()) {
                throw reject(where + "는 객체여야 합니다");
            }
            long amount = integral(item, "amount");
            long day = integral(item, "billing_day");
            if (amount < 0 || day < 1 || day > 31) {
                throw reject(where + " 금액(0 이상)·결제일(1~31) 범위 오류");
            }
            charges.add(new Charge(amount, (int) day));
        }
        expect("demo_forecast.fixed_schedule 개수", charges.size(), fixedCount);
        long sum = charges.stream().mapToLong(Charge::amount).sum();
        expect("demo_forecast.fixed_schedule 금액 합계", sum, fixedTotal);

        JsonNode avgNode = demo.get("variable_daily_average");
        if (avgNode == null || !avgNode.isString()) {
            throw reject("demo_forecast.variable_daily_average는 10진수 문자열이어야 합니다(부동소수 금지)");
        }
        BigDecimal avg;
        try {
            avg = new BigDecimal(avgNode.asString());
        } catch (NumberFormatException ex) {
            throw reject("demo_forecast.variable_daily_average 형식 오류");
        }
        if (avg.signum() < 0 || avg.scale() > 2) {
            throw reject("demo_forecast.variable_daily_average는 0 이상, 소수 2자리 이하여야 합니다");
        }
        expect("demo_forecast.variable_daily_average", avgNode.asString(), e.variableDailyAverage());
        long predicted = integral(demo, "predicted_monthly_expense");
        expect("demo_forecast.predicted_monthly_expense", predicted, e.predictedMonthlyExpense());
        long longTerm = integral(demo, "long_term_monthly_expense");
        expect("demo_forecast.long_term_monthly_expense", longTerm, e.longTermMonthlyExpense());
        // 표시용 일평균(소수 2자리)으로 다시 올림한 값은 반올림 전 일평균 기준 값과 최대 1원 다를 수 있다(0.005 × 31 < 1)
        checkWithinOne("predicted_monthly_expense", fixedTotal, avg, new BigDecimal("31"), predicted);
        checkWithinOne("long_term_monthly_expense", fixedTotal, avg, new BigDecimal("30.4375"), longTerm);

        return new Loaded(path.getFileName().toString(), fileSha, recorded, recomputed, e.toolVersion(),
                e.rulesVersion(), e.preprocessVersion(), e.sourceSha256(),
                new DemoInput(asOf, observed, fixedTotal, List.copyOf(charges), avg, predicted, longTerm));
    }

    private static void checkWithinOne(String field, long fixed, BigDecimal avg, BigDecimal days, long recorded) {
        BigDecimal raw = BigDecimal.valueOf(fixed).add(avg.multiply(days));
        BigDecimal up = raw.setScale(0, RoundingMode.CEILING);
        if (up.subtract(BigDecimal.valueOf(recorded)).abs().compareTo(BigDecimal.ONE) > 0) {
            throw reject("demo_forecast." + field + "가 고정비 + 일평균 × 일수 관계와 1원 넘게 다릅니다");
        }
    }

    private static IllegalStateException reject(String message) {
        return new IllegalStateException(ENV + " 입력 거부: " + message);
    }

    private static JsonNode object(JsonNode parent, String field) {
        JsonNode n = parent.get(field);
        if (n == null || !n.isObject()) {
            throw reject("필수 필드 없음 또는 객체 아님: " + field);
        }
        return n;
    }

    private static String text(JsonNode parent, String field) {
        JsonNode n = parent.get(field);
        if (n == null || !n.isString()) {
            throw reject("필수 필드 없음 또는 문자열 아님: " + field);
        }
        return n.asString();
    }

    private static long integral(JsonNode parent, String field) {
        JsonNode n = parent.get(field);
        if (n == null || !n.isIntegralNumber()) {
            throw reject("필수 필드 없음 또는 정수 아님: " + field);
        }
        return n.bigIntegerValue().longValueExact();
    }

    private static void expectText(JsonNode parent, String field, String expected) {
        expect(field, text(parent, field), expected);
    }

    private static void expect(String field, Object actual, Object expected) {
        if (!actual.equals(expected)) {
            throw reject(field + " 값 불일치: " + actual + " (기대 " + expected + ")");
        }
    }

    /**
     * Python {@code json.dumps(v, ensure_ascii=False, sort_keys=True, separators=(",", ":"))}와 같은 정규 JSON
     * (평가 도구 {@code canonical_json}). 정수는 그대로, 부동소수는 결과에 없어야 한다(있으면 재계산 불가로 실패).
     */
    static String canonicalJson(JsonNode node) {
        StringBuilder out = new StringBuilder();
        writeCanonical(node, out);
        return out.toString();
    }

    private static void writeCanonical(JsonNode n, StringBuilder out) {
        if (n.isObject()) {
            out.append('{');
            boolean first = true;
            for (String key : new TreeSet<>(n.propertyNames())) {   // 키는 ASCII라 UTF-16 순서 = 코드 포인트 순서
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(key, out);
                out.append(':');
                writeCanonical(n.get(key), out);
            }
            out.append('}');
        } else if (n.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode item : n) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeCanonical(item, out);
            }
            out.append(']');
        } else if (n.isString()) {
            writeString(n.asString(), out);
        } else if (n.isIntegralNumber()) {
            out.append(n.bigIntegerValue());
        } else if (n.isBoolean()) {
            out.append(n.booleanValue());
        } else if (n.isNull()) {
            out.append("null");
        } else {
            throw reject("정규 JSON 재계산 불가: 정수가 아닌 숫자 등 지원하지 않는 값");
        }
    }

    private static void writeString(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ===== 독립 산식 (SPEC §3.D 계약) =====

    /** 급여 규칙의 독립 표현. 계산기에는 {@link #toSchedule()}로 같은 값을 넘긴다 */
    record Pay(boolean biweekly, long amount, int payday, LocalDate anchor) {

        static Pay monthly(long amount, int payday) {
            return new Pay(false, amount, payday, null);
        }

        static Pay biweekly(long amount, LocalDate anchor) {
            return new Pay(true, amount, 0, anchor);
        }

        PaySchedule toSchedule() {
            return biweekly ? PaySchedule.biweekly(amount, anchor) : PaySchedule.monthly(amount, payday);
        }
    }

    record Outcome(long monthlyIncome, long netCashflow, RunwayStatus status, LocalDate startDate, LocalDate endDate,
                   LocalDate shortageDate, LocalDate recoveryDate, LocalDate depletionDate,
                   boolean depletesBeyondHorizon, Long runwayDays, BigDecimal runwayMonths,
                   BigDecimal minExact, LocalDate minDate, long minDisplay,
                   LocalDate firstPayday, BigDecimal preOnFirstPayday, BigDecimal postOnFirstPayday,
                   List<YearMonth> months, List<Long> monthEndsByDayFormula, List<Long> monthEndsByMonthRecursion) {
    }

    static final class Oracle {

        private final BigDecimal startBalance;
        private final LocalDate asOf;
        private final LocalDate start;
        private final Pay pay;
        private final BigDecimal payAmount;
        private final BigDecimal avg;
        private final List<Charge> charges;

        Oracle(long startBalance, LocalDate asOf, Pay pay, BigDecimal avg, List<Charge> charges) {
            this.startBalance = BigDecimal.valueOf(startBalance);
            this.asOf = asOf;
            this.start = asOf.plusDays(1);   // SPEC §3.D: balance_as_of 다음 날부터
            this.pay = pay;
            this.payAmount = BigDecimal.valueOf(pay.amount());
            this.avg = avg;
            this.charges = charges;
        }

        /** 환산 월급: MONTHLY는 그대로, BIWEEKLY는 × 26 ÷ 12 버림(양수 정수 나눗셈) */
        long monthlyIncome() {
            if (!pay.biweekly()) {
                return pay.amount();
            }
            return BigInteger.valueOf(pay.amount()).multiply(BigInteger.valueOf(26))
                    .divide(BigInteger.valueOf(12)).longValueExact();
        }

        /** [from, to] 안의 지급 횟수 (to < from이면 0) */
        long paydays(LocalDate from, LocalDate to) {
            if (to.isBefore(from)) {
                return 0;
            }
            if (pay.biweekly()) {
                // anchor + 14n ≤ x 인 n의 개수 차이: ⌊(x − anchor)/14⌋ − ⌊(from − 1 − anchor)/14⌋
                return Math.floorDiv(ChronoUnit.DAYS.between(pay.anchor(), to), 14L)
                        - Math.floorDiv(ChronoUnit.DAYS.between(pay.anchor(), from) - 1, 14L);
            }
            long count = 0;
            for (YearMonth m = YearMonth.from(from); !m.isAfter(YearMonth.from(to)); m = m.plusMonths(1)) {
                LocalDate d = m.atDay(pay.payday());   // payday ≤ 28이라 모든 달에 있다
                if (!d.isBefore(from) && !d.isAfter(to)) {
                    count++;
                }
            }
            return count;
        }

        /** [from, to] 안에 결제일(말일보다 크면 말일)이 오는 고정비 합계 */
        BigDecimal fixed(LocalDate from, LocalDate to) {
            long total = 0;
            if (to.isBefore(from)) {
                return BigDecimal.ZERO;
            }
            for (YearMonth m = YearMonth.from(from); !m.isAfter(YearMonth.from(to)); m = m.plusMonths(1)) {
                for (Charge c : charges) {
                    LocalDate d = m.atDay(Math.min(c.billingDay(), m.lengthOfMonth()));
                    if (!d.isBefore(from) && !d.isAfter(to)) {
                        total = Math.addExact(total, c.amount());
                    }
                }
            }
            return BigDecimal.valueOf(total);
        }

        /** d의 급여 전 잔액(그날 일평균·고정비 반영, 그날 급여 미반영) — 닫힌 식, 누적 반복 없음 */
        BigDecimal beforePay(LocalDate d) {
            return startBalance
                    .subtract(avg.multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(asOf, d))))
                    .subtract(fixed(start, d))
                    .add(payAmount.multiply(BigDecimal.valueOf(paydays(start, d.minusDays(1)))));
        }

        /** d의 하루 끝 잔액(그날 급여까지) */
        BigDecimal endOfDay(LocalDate d) {
            return startBalance
                    .subtract(avg.multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(asOf, d))))
                    .subtract(fixed(start, d))
                    .add(payAmount.multiply(BigDecimal.valueOf(paydays(start, d))));
        }

        Outcome run() {
            YearMonth firstMonth = YearMonth.from(asOf);
            LocalDate end = firstMonth.plusMonths(59).atEndOfMonth();   // 기준일이 속한 달 + 59개월의 말일
            long income = monthlyIncome();
            long net = income - longTerm;

            BigDecimal min = startBalance;   // 시작 잔액도 비교에 포함 (SPEC §3.D)
            LocalDate minDate = asOf;
            LocalDate firstNonPositive = null;
            LocalDate firstPayday = null;
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                BigDecimal pre = beforePay(d);
                if (pre.compareTo(min) < 0) {
                    min = pre;
                    minDate = d;
                }
                if (firstNonPositive == null && pre.signum() <= 0) {
                    firstNonPositive = d;
                }
                if (firstPayday == null && paydays(d, d) == 1) {
                    firstPayday = d;
                }
            }
            LocalDate recovery = null;
            if (firstNonPositive != null) {
                for (LocalDate d = firstNonPositive; !d.isAfter(end); d = d.plusDays(1)) {
                    if (endOfDay(d).signum() > 0) {
                        recovery = d;
                        break;
                    }
                }
            }

            RunwayStatus status;
            LocalDate shortage = null;
            LocalDate recoveryDate = null;
            LocalDate depletion = null;
            if (net >= 0) {
                status = firstNonPositive == null ? RunwayStatus.SUSTAINABLE : RunwayStatus.CASH_SHORTAGE;
                if (firstNonPositive != null) {
                    shortage = firstNonPositive;
                    recoveryDate = recovery;
                }
            } else {
                status = RunwayStatus.DEPLETING;
                depletion = firstNonPositive;
            }
            Long days = depletion == null ? null : ChronoUnit.DAYS.between(asOf, depletion);
            BigDecimal months = days == null ? null
                    : BigDecimal.valueOf(days).divide(new BigDecimal("30.4375"), 1, RoundingMode.DOWN);

            List<YearMonth> ym = new ArrayList<>();
            List<Long> byDay = new ArrayList<>();
            List<Long> byMonth = new ArrayList<>();
            BigDecimal running = startBalance;
            for (int i = 0; i < 60; i++) {
                YearMonth m = firstMonth.plusMonths(i);
                ym.add(m);
                byDay.add(truncate(endOfDay(m.atEndOfMonth())));
                // 월 단위 점화식: 이전 월말 − 계산 대상 일수 × 일평균 − 그달 고정비 + 그달 급여
                LocalDate from = m.atDay(1).isBefore(start) ? start : m.atDay(1);
                LocalDate to = m.atEndOfMonth();
                long counted = to.isBefore(from) ? 0 : ChronoUnit.DAYS.between(from, to) + 1;
                running = running
                        .subtract(avg.multiply(BigDecimal.valueOf(counted)))
                        .subtract(fixed(from, to))
                        .add(payAmount.multiply(BigDecimal.valueOf(paydays(from, to))));
                byMonth.add(truncate(running));
            }
            BigDecimal preFirst = firstPayday == null ? null : beforePay(firstPayday);
            BigDecimal postFirst = firstPayday == null ? null : endOfDay(firstPayday);
            return new Outcome(income, net, status, start, end, shortage, recoveryDate, depletion,
                    net < 0 && depletion == null, days, months, min, minDate, truncate(min),
                    firstPayday, preFirst, postFirst, ym, byDay, byMonth);
        }

        private long longTerm;

        Oracle withLongTerm(long value) {
            this.longTerm = value;
            return this;
        }

        /** 0 방향 버림 (SPEC §2.3 시뮬레이션 잔액 표시) */
        static long truncate(BigDecimal exact) {
            return exact.toBigInteger().longValueExact();
        }
    }

    // ===== 시나리오 (DATASET §7) =====

    /**
     * DATASET §7 기록값. {@code minBalance}는 §2.11 현재 계약(급여 직전) 기준 잠정값이며, §7 과거 기록
     * (급여일 전날 하루 끝 잔액)은 {@code historicalMin}으로 따로 둔다. null = 기록 없음.
     */
    record Documented(long monthlyIncome, long netCashflow, RunwayStatus status, LocalDate shortageDate,
                      LocalDate recoveryDate, LocalDate depletionDate, Long runwayDays, String runwayMonths,
                      Long minBalance, Long historicalMin) {
    }

    record Scenario(String name, long startBalance, Pay pay, Documented documented) {
    }

    private static final Pay BIWEEKLY_BASE = Pay.biweekly(2_690_000L, LocalDate.of(2019, 9, 27)); // $2,000 × 1,345 가정

    static final Scenario BASIC = new Scenario("기본", 5_000_000L, BIWEEKLY_BASE,
            new Documented(5_828_333L, 3_004_860L, RunwayStatus.SUSTAINABLE, null, null, null, null, null,
                    3_079_208L, 3_107_252L));
    static final Scenario SHORTAGE = new Scenario("잔액 부족", 300_000L, BIWEEKLY_BASE,
            new Documented(5_828_333L, 3_004_860L, RunwayStatus.CASH_SHORTAGE, LocalDate.of(2019, 10, 2),
                    LocalDate.of(2019, 10, 11), null, null, null, -1_620_792L, -1_592_747L));
    static final Scenario DECREASE = new Scenario("급여 감소", 5_000_000L, Pay.monthly(2_000_000L, 25),
            new Documented(2_000_000L, -823_473L, RunwayStatus.DEPLETING, null, null, LocalDate.of(2020, 1, 24),
                    115L, "3.7", null, null));
    /** §7은 급여일을 적지 않았다. 급여 0원이라 급여일은 결과에 영향이 없다(테스트에서 1일·28일로 확인) */
    static final Scenario QUIT = new Scenario("퇴사", 5_000_000L, Pay.monthly(0L, 25),
            new Documented(0L, -2_823_473L, RunwayStatus.DEPLETING, null, null, LocalDate.of(2019, 11, 16),
                    46L, "1.5", null, null));
    static final Scenario PAYDAY_SHORTAGE = new Scenario("급여일 직전 부족", 300_000L, Pay.monthly(3_039_248L, 28),
            new Documented(3_039_248L, 215_775L, RunwayStatus.CASH_SHORTAGE, LocalDate.of(2019, 10, 2),
                    LocalDate.of(2019, 10, 28), null, null, null, -2_326_195L, -2_298_150L));

    private static Loaded cached;

    private static synchronized Loaded realInput() {
        if (cached == null) {
            cached = load(System.getenv(ENV), REAL);
        }
        return cached;
    }

    static RunwayInput calculatorInput(Scenario s, DemoInput demo) {
        List<DailyDeduction.FixedCharge> fixed = new ArrayList<>();
        for (int i = 0; i < demo.fixedSchedule().size(); i++) {
            Charge c = demo.fixedSchedule().get(i);
            fixed.add(new DailyDeduction.FixedCharge("fixed-" + (i + 1), c.amount(), c.billingDay()));
        }
        return new RunwayInput(s.startBalance(), demo.asOf(), s.pay().toSchedule(),
                new DailyDeduction.VariableOnly(demo.variableDailyAverage(), fixed), demo.longTermMonthlyExpense());
    }

    static Outcome oracle(Scenario s, DemoInput demo) {
        return new Oracle(s.startBalance(), demo.asOf(), s.pay(), demo.variableDailyAverage(), demo.fixedSchedule())
                .withLongTerm(demo.longTermMonthlyExpense())
                .run();
    }

    static void verify(Scenario s) {
        Loaded in = realInput();
        Outcome o = oracle(s, in.demo());
        RunwayResult r = RunwayCalculator.calculate(calculatorInput(s, in.demo()));
        Documented doc = s.documented();
        String n = "[" + s.name() + "] ";
        SoftAssertions soft = new SoftAssertions();

        // 1층: 독립 산식 ↔ DATASET 기록값
        soft.assertThat(o.monthlyIncome()).as(n + "산식 환산 월급 vs 기록").isEqualTo(doc.monthlyIncome());
        soft.assertThat(o.netCashflow()).as(n + "산식 순현금흐름 vs 기록").isEqualTo(doc.netCashflow());
        soft.assertThat(o.status()).as(n + "산식 상태 vs 기록").isEqualTo(doc.status());
        soft.assertThat(o.shortageDate()).as(n + "산식 부족일 vs 기록").isEqualTo(doc.shortageDate());
        soft.assertThat(o.recoveryDate()).as(n + "산식 회복일 vs 기록").isEqualTo(doc.recoveryDate());
        soft.assertThat(o.depletionDate()).as(n + "산식 소진일 vs 기록").isEqualTo(doc.depletionDate());
        soft.assertThat(o.runwayDays()).as(n + "산식 소진 일수 vs 기록").isEqualTo(doc.runwayDays());
        soft.assertThat(o.runwayMonths() == null ? null : o.runwayMonths().toPlainString())
                .as(n + "산식 소진 개월 수 vs 기록").isEqualTo(doc.runwayMonths());
        if (doc.minBalance() != null) {
            soft.assertThat(o.minDisplay()).as(n + "산식 최저 잔액 vs 현재 계약 잠정값").isEqualTo(doc.minBalance());
        }

        // 2층: 계산기 실제 결과 ↔ 독립 산식
        soft.assertThat(r.status()).as(n + "계산기 상태").isEqualTo(o.status());
        soft.assertThat(r.monthlyIncome()).as(n + "계산기 환산 월급").isEqualTo(o.monthlyIncome());
        soft.assertThat(r.longTermMonthlyExpense()).as(n + "계산기 장기 월 지출").isEqualTo(in.demo().longTermMonthlyExpense());
        soft.assertThat(r.netCashflow()).as(n + "계산기 순현금흐름").isEqualTo(o.netCashflow());
        soft.assertThat(r.startDate()).as(n + "계산기 시작일").isEqualTo(o.startDate());
        soft.assertThat(r.endDate()).as(n + "계산기 종료일").isEqualTo(o.endDate());
        soft.assertThat(r.shortageDate()).as(n + "계산기 부족일").isEqualTo(o.shortageDate());
        soft.assertThat(r.recoveryDate()).as(n + "계산기 회복일").isEqualTo(o.recoveryDate());
        soft.assertThat(r.depletionDate()).as(n + "계산기 소진일").isEqualTo(o.depletionDate());
        soft.assertThat(r.depletionMonth()).as(n + "계산기 소진 월")
                .isEqualTo(o.depletionDate() == null ? null : YearMonth.from(o.depletionDate()));
        soft.assertThat(r.depletesBeyondHorizon()).as(n + "계산기 기간 밖 소진").isEqualTo(o.depletesBeyondHorizon());
        soft.assertThat(r.runwayDays()).as(n + "계산기 소진 일수").isEqualTo(o.runwayDays());
        soft.assertThat(r.runwayMonths() == null ? null : r.runwayMonths().toPlainString())
                .as(n + "계산기 소진 개월 수(scale 1)")
                .isEqualTo(o.runwayMonths() == null ? null : o.runwayMonths().toPlainString());
        soft.assertThat(r.minBalance()).as(n + "계산기 최저 잔액").isEqualTo(o.minDisplay());
        soft.assertThat(r.monthlyBalances()).as(n + "계산기 월말 잔액 개수").hasSize(60);
        soft.assertThat(r.monthlyBalances().stream().map(RunwayResult.MonthlyBalance::month).toList())
                .as(n + "계산기 월말 잔액 월 순서").isEqualTo(o.months());
        List<Long> actualEnds = r.monthlyBalances().stream().map(RunwayResult.MonthlyBalance::endBalance).toList();
        soft.assertThat(firstMismatch(actualEnds, o.monthEndsByDayFormula(), o.months()))
                .as(n + "계산기 월말 잔액 vs 날짜별 닫힌 식 (첫 불일치)").isEmpty();

        // 3층: 두 독립 산식끼리
        soft.assertThat(firstMismatch(o.monthEndsByMonthRecursion(), o.monthEndsByDayFormula(), o.months()))
                .as(n + "월 단위 점화식 vs 날짜별 닫힌 식 (첫 불일치)").isEmpty();

        long matches = countMatches(actualEnds, o.monthEndsByDayFormula());
        System.out.printf("[D1-RUNWAY] %s: status=%s net=%d income=%d shortage=%s recovery=%s depletion=%s days=%s "
                        + "months=%s min=%d(oracle %d, exact %s on %s, historical %s) firstPayday=%s pre=%s post=%s "
                        + "monthEnds=%d/60 calculator=oracle, monthRecursion=dayFormula %s%n",
                s.name(), r.status(), r.netCashflow(), r.monthlyIncome(), r.shortageDate(), r.recoveryDate(),
                r.depletionDate(), r.runwayDays(), r.runwayMonths(), r.minBalance(), o.minDisplay(),
                o.minExact().toPlainString(), o.minDate(), doc.historicalMin(), o.firstPayday(),
                o.preOnFirstPayday() == null ? null : o.preOnFirstPayday().toPlainString(),
                o.postOnFirstPayday() == null ? null : o.postOnFirstPayday().toPlainString(),
                matches, o.monthEndsByMonthRecursion().equals(o.monthEndsByDayFormula()));
        soft.assertAll();
    }

    private static String firstMismatch(List<Long> actual, List<Long> expected, List<YearMonth> months) {
        if (actual.size() != expected.size()) {
            return "개수 " + actual.size() + " vs " + expected.size();
        }
        for (int i = 0; i < actual.size(); i++) {
            if (!actual.get(i).equals(expected.get(i))) {
                return "첫 불일치 " + months.get(i) + ": " + actual.get(i) + " vs " + expected.get(i)
                        + " (불일치 " + (actual.size() - countMatches(actual, expected)) + "개)";
            }
        }
        return "";
    }

    private static long countMatches(List<Long> a, List<Long> b) {
        long c = 0;
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            if (a.get(i).equals(b.get(i))) {
                c++;
            }
        }
        return c;
    }

    // ===== 실제 비공개 입력으로 검증 =====

    @Nested
    class RealD1Input {

        @Test
        void inputIdentityAndIntegrity() {
            Loaded in = realInput();
            assertThat(in.fileSha256()).as("파일 SHA-256").isEqualTo(REAL.fileSha256());
            assertThat(in.recordedReproducibleSha256()).as("기록된 reproducible_sha256").isEqualTo(REAL.reproducibleSha256());
            assertThat(in.recomputedReproducibleSha256()).as("정규 JSON 재계산 reproducible_sha256")
                    .isEqualTo(REAL.reproducibleSha256());
            assertThat(in.sourceSha256()).as("원본 입력 SHA-256 기록").isEqualTo(REAL.sourceSha256());
            assertThat(in.demo().fixedSchedule()).as("고정비 일정 개수").hasSize(9);
            assertThat(in.demo().variableDailyAverage()).as("일평균(정확한 10진수)").isEqualTo(new BigDecimal("28044.30"));
            System.out.printf("[D1-RUNWAY] input=%s fileSha256=%s reproducible(recorded=recomputed)=%s source=%s "
                            + "tool=%s rules=%s preprocess=%s asOf=%s observed=%d fixed=%d(%d items) avg=%s predicted=%d "
                            + "longTerm=%d%n",
                    in.fileName(), in.fileSha256(), in.recomputedReproducibleSha256(), in.sourceSha256(),
                    in.toolVersion(), in.rulesVersion(), in.preprocessVersion(), in.demo().asOf(),
                    in.demo().observedDays(), in.demo().fixedMonthlyTotal(), in.demo().fixedSchedule().size(),
                    in.demo().variableDailyAverage().toPlainString(), in.demo().predictedMonthlyExpense(),
                    in.demo().longTermMonthlyExpense());
        }

        @Test
        void basic() {
            verify(BASIC);
        }

        @Test
        void cashShortage() {
            verify(SHORTAGE);
        }

        @Test
        void salaryDecrease() {
            verify(DECREASE);
        }

        @Test
        void quit() {
            verify(QUIT);
            DemoInput demo = realInput().demo();
            RunwayResult at25 = RunwayCalculator.calculate(calculatorInput(QUIT, demo));
            for (int payday : new int[] {1, 28}) {
                Scenario other = new Scenario("퇴사(급여일 " + payday + ")", QUIT.startBalance(), Pay.monthly(0L, payday),
                        QUIT.documented());
                assertThat(RunwayCalculator.calculate(calculatorInput(other, demo)))
                        .as("[퇴사] 급여 0원이면 급여일과 무관").isEqualTo(at25);
            }
        }

        @Test
        void shortageBeforePayday() {
            verify(PAYDAY_SHORTAGE);
        }
    }

    // ===== 입력 검증 (인공 fixture만, 실제 데이터 없음) =====

    @Nested
    class InputContract {

        @TempDir
        Path dir;

        private static final String FAKE_SOURCE = "0".repeat(63) + "1";

        /** 인공 결과 JSON. 일정·금액은 임의 값이다 */
        private Fixture fixture(String fileName, Consumer<Map<String, Object>> reproMutator,
                                Consumer<Map<String, Object>> demoMutator, String recordedOverride) throws IOException {
            Map<String, Object> demo = map("as_of_date", "2019-10-01", "status", "OK", "observed_days", 92,
                    "low_confidence", false, "fixed_item_count", 2, "fixed_monthly_total", 150_000,
                    "fixed_schedule", List.of(map("amount", 100_000, "billing_day", 5), map("amount", 50_000, "billing_day", 31)),
                    "variable_daily_average", "1000.50", "predicted_monthly_expense", 181_016,
                    "long_term_monthly_expense", 180_453, "target_month", "2019-10");
            demoMutator.accept(demo);
            Map<String, Object> repro = map("result_kind", REAL.resultKind(), "result_schema", REAL.resultSchema(),
                    "tool_version", REAL.toolVersion(),
                    "rules", map("analytics_version", REAL.rulesVersion(), "preprocess_version", REAL.preprocessVersion()),
                    "input", map("sha256", FAKE_SOURCE, "file_name", "artificial.csv"),
                    "demo_forecast", demo, "limitations", List.of("인공 fixture \"검증\"용\n"));
            reproMutator.accept(repro);
            String reproSha = sha256(canonicalJson(JSON.valueToTree(repro)).getBytes(StandardCharsets.UTF_8));
            String recorded = recordedOverride == null ? reproSha : recordedOverride;
            Map<String, Object> doc = map("reproducible", repro, "reproducible_sha256", recorded,
                    "result_kind", REAL.resultKind(), "run_metadata", map("generated_at", "2026-12-08T00:00:00+00:00"));
            byte[] bytes = JSON.writeValueAsBytes(doc);
            Path path = dir.resolve(fileName);
            Files.write(path, bytes);
            Expected expected = new Expected(sha256(bytes), recorded, FAKE_SOURCE, REAL.toolVersion(), REAL.rulesVersion(),
                    REAL.preprocessVersion(), REAL.resultSchema(), REAL.resultKind(), LocalDate.of(2019, 10, 1),
                    92, 2, 150_000L, "1000.50", 181_016L, 180_453L);
            return new Fixture(path, expected);
        }

        private Fixture fixture(String fileName) throws IOException {
            return fixture(fileName, r -> { }, d -> { }, null);
        }

        private Fixture demoChanged(String fileName, Consumer<Map<String, Object>> demoMutator) throws IOException {
            return fixture(fileName, r -> { }, demoMutator, null);
        }

        @Test
        void canonicalJsonMatchesPythonToolRule() {
            // 평가 도구 canonical_json(Python)으로 만든 기대 문자열·해시 (2026-12-08 생성, 값 = 한글 + " + \ + 줄바꿈 + 탭 + U+0001.
            // 처음 적은 해시 f1a16c…는 셸 인용 오류로 다른 값을 해시한 것이라 1회차 실행에서 실패했고, 스크립트 파일로 다시 만들어 고쳤다)
            String input = "{\"c\":{\"z\":123456789012345678901234567890,\"y\":\"28044.30\"},\"b\":[1,true,null,\"x\"],"
                    + "\"a\":\"한글\\\"\\\\\\n\\t\\u0001\"}";
            String expected = "{\"a\":\"한글\\\"\\\\\\n\\t\\u0001\",\"b\":[1,true,null,\"x\"],"
                    + "\"c\":{\"y\":\"28044.30\",\"z\":123456789012345678901234567890}}";
            String canonical = canonicalJson(JSON.readTree(input));
            assertThat(canonical).isEqualTo(expected);
            assertThat(sha256(canonical.getBytes(StandardCharsets.UTF_8)))
                    .isEqualTo("d0ab725dd413ae00b756af411eddaabef11ad0afc1daa8571376bdb5b5c59cbe");
            assertThatThrownBy(() -> canonicalJson(JSON.readTree("{\"x\":1.5}")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("재계산 불가");
        }

        @Test
        void acceptsWellFormedArtificialResult() throws IOException {
            Fixture f = fixture("ok.json");
            Loaded in = load(f.path().toString(), f.expected());
            assertThat(in.recomputedReproducibleSha256()).isEqualTo(in.recordedReproducibleSha256());
            assertThat(in.demo().fixedSchedule()).containsExactly(new Charge(100_000, 5), new Charge(50_000, 31));
            assertThat(in.demo().variableDailyAverage()).isEqualTo(new BigDecimal("1000.50"));
            assertThat(in.demo().longTermMonthlyExpense()).isEqualTo(180_453L);
        }

        @Test
        void missingEnvironmentValueFailsInsteadOfSkipping() {
            for (String v : new String[] {null, "", "   "}) {
                assertThatThrownBy(() -> load(v, REAL)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("환경 변수 " + ENV + "가 없습니다");
            }
        }

        @Test
        void missingFileFails() {
            assertThatThrownBy(() -> load(dir.resolve("absent.json").toString(), REAL))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("입력 파일이 없습니다");
            assertThatThrownBy(() -> load(dir.toString(), REAL))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("입력 파일이 없습니다");
        }

        @Test
        void fileHashMismatchFails() throws IOException {
            Fixture f = fixture("hash.json");
            assertThatThrownBy(() -> load(f.path().toString(), f.expected().withFileSha256("0".repeat(64))))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("파일 SHA-256 불일치");
        }

        @Test
        void recordedReproducibleHashMismatchFails() throws IOException {
            Fixture f = fixture("recorded.json");
            assertThatThrownBy(() -> load(f.path().toString(), f.expected().withReproducibleSha256("a".repeat(64))))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("기록된 reproducible_sha256 불일치");
        }

        @Test
        void tamperedReproducibleBlockFailsRecomputation() throws IOException {
            Fixture f = fixture("tampered.json", r -> { }, d -> { }, "b".repeat(64));
            assertThatThrownBy(() -> load(f.path().toString(), f.expected()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("재계산 해시 불일치");
        }

        @Test
        void versionAndKindMismatchesFail() throws IOException {
            Fixture tool = fixture("tool.json", r -> r.put("tool_version", "eval-baseline-reimpl-1"), d -> { }, null);
            Fixture rules = fixture("rules.json",
                    r -> r.put("rules", map("analytics_version", "rules-v4", "preprocess_version", REAL.preprocessVersion())),
                    d -> { }, null);
            Fixture prep = fixture("prep.json",
                    r -> r.put("rules", map("analytics_version", REAL.rulesVersion(), "preprocess_version", "x")), d -> { }, null);
            Fixture kind = fixture("kind.json", r -> r.put("result_kind", "BASELINE"), d -> { }, null);
            Fixture source = fixture("source.json", r -> r.put("input", map("sha256", "c".repeat(64))), d -> { }, null);
            Fixture noDemo = fixture("nodemo.json", r -> r.remove("demo_forecast"), d -> { }, null);
            assertRejected(tool, "tool_version");
            assertRejected(rules, "analytics_version");
            assertRejected(prep, "preprocess_version");
            assertRejected(kind, "result_kind");
            assertRejected(source, "sha256 값 불일치");
            assertRejected(noDemo, "demo_forecast");
        }

        @Test
        void malformedDemoContractFails() throws IOException {
            assertRejected(demoChanged("avg-number.json", d -> d.put("variable_daily_average", 1000)),
                    "variable_daily_average는 10진수 문자열");
            assertRejected(demoChanged("avg-scale.json", d -> d.put("variable_daily_average", "1000.505")),
                    "소수 2자리 이하");
            assertRejected(demoChanged("sum.json", d -> d.put("fixed_monthly_total", 150_001)), "fixed_monthly_total");
            assertRejected(demoChanged("count.json", d -> d.put("fixed_schedule", List.of(map("amount", 150_000, "billing_day", 5)))),
                    "fixed_schedule 개수");
            assertRejected(demoChanged("noday.json",
                    d -> d.put("fixed_schedule", List.of(map("amount", 100_000), map("amount", 50_000, "billing_day", 31)))),
                    "billing_day");
            assertRejected(demoChanged("day0.json",
                    d -> d.put("fixed_schedule", List.of(map("amount", 100_000, "billing_day", 0), map("amount", 50_000, "billing_day", 31)))),
                    "범위 오류");
            assertRejected(demoChanged("status.json", d -> d.put("status", "INSUFFICIENT_DATA")), "status");
            assertRejected(demoChanged("low.json", d -> d.put("low_confidence", true)), "low_confidence");
            assertRejected(demoChanged("asof.json", d -> d.put("as_of_date", "2019-09-01")), "as_of_date");
            assertRejected(demoChanged("observed.json", d -> d.put("observed_days", 91)), "observed_days");
            assertRejected(demoChanged("longterm.json", d -> d.put("long_term_monthly_expense", 180_454)),
                    "long_term_monthly_expense");
        }

        @Test
        void oracleMatchesHandArithmeticOnArtificialInput() {
            // 인공 입력: 2019-10-01 기준, 잔액 1,000, 일평균 100.50, 고정비 (300, 3일), MONTHLY 500원 5일
            Oracle o = new Oracle(1_000, LocalDate.of(2019, 10, 1), Pay.monthly(500, 5), new BigDecimal("100.50"),
                    List.of(new Charge(300, 3))).withLongTerm(3_359L);
            // 10-03 급여 전 = 1,000 − 2 × 100.50 − 300 = 499.00, 10-05 급여 전 = 1,000 − 4 × 100.50 − 300 = 298.00
            assertThat(o.beforePay(LocalDate.of(2019, 10, 3))).isEqualByComparingTo("499.00");
            assertThat(o.beforePay(LocalDate.of(2019, 10, 5))).isEqualByComparingTo("298.00");
            assertThat(o.endOfDay(LocalDate.of(2019, 10, 5))).isEqualByComparingTo("798.00");
            // 10-08 급여 전 = 1,000 − 7 × 100.50 − 300 + 500 = 496.50 / 10월 말 = 1,000 − 30 × 100.50 − 300 + 500 = −1,815.00
            assertThat(o.beforePay(LocalDate.of(2019, 10, 8))).isEqualByComparingTo("496.50");
            Outcome out = o.run();
            assertThat(out.monthEndsByDayFormula().get(0)).isEqualTo(-1_815L);
            assertThat(out.monthEndsByMonthRecursion()).isEqualTo(out.monthEndsByDayFormula());
            assertThat(Oracle.truncate(new BigDecimal("-0.40"))).isZero();
            assertThat(Oracle.truncate(new BigDecimal("-1620792.70"))).isEqualTo(-1_620_792L);
            // BIWEEKLY anchor 2019-09-27: 10-11, 10-25 지급 → 10월 2회, 2019-10-02~2019-12-31 6회(10-11·25, 11-08·22, 12-06·20)
            Oracle b = new Oracle(0, LocalDate.of(2019, 10, 1), Pay.biweekly(2_690_000, LocalDate.of(2019, 9, 27)),
                    BigDecimal.ZERO, List.of());
            assertThat(b.paydays(LocalDate.of(2019, 10, 2), LocalDate.of(2019, 10, 31))).isEqualTo(2);
            assertThat(b.paydays(LocalDate.of(2019, 10, 11), LocalDate.of(2019, 10, 11))).isEqualTo(1);
            assertThat(b.paydays(LocalDate.of(2019, 10, 12), LocalDate.of(2019, 10, 24))).isZero();
            assertThat(b.paydays(LocalDate.of(2019, 10, 2), LocalDate.of(2019, 12, 31))).isEqualTo(6);
            assertThat(b.monthlyIncome()).isEqualTo(5_828_333L);
            // 2월 말일 보정: 31일 결제 → 2020-02-29
            Oracle f = new Oracle(0, LocalDate.of(2020, 1, 31), Pay.monthly(0, 1), BigDecimal.ZERO,
                    List.of(new Charge(10, 31)));
            assertThat(f.fixed(LocalDate.of(2020, 2, 1), LocalDate.of(2020, 2, 28))).isEqualByComparingTo("0");
            assertThat(f.fixed(LocalDate.of(2020, 2, 1), LocalDate.of(2020, 2, 29))).isEqualByComparingTo("10");
        }

        private void assertRejected(Fixture f, String messagePart) {
            assertThatThrownBy(() -> load(f.path().toString(), f.expected()))
                    .as(f.path().getFileName().toString())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining(messagePart);
        }
    }

    record Fixture(Path path, Expected expected) {
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
