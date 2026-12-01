package com.soloproject.backend.analysis.forecast;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 테스트 전용 독립 계산 오라클: P4 Python {@code app/domain/forecast.py}의 규칙을 정확한 정수 연산으로 다시 계산한다
 * (운영 코드는 이 공식을 구현하지 않는다). 실제 Python과의 일치는 {@code ForecastMeasurement}에서 확인한다.
 * 5-9 전체 파이프라인 테스트(다른 패키지)도 쓰므로 public이다(계산은 그대로).
 */
public final class ForecastOracle {

    private ForecastOracle() {
    }

    public record Tx(long id, LocalDate date, String normalized, String description, long amount, String expenseType,
              Integer billingDay, boolean anomaly) {
    }

    public record Item(String name, long amount, int billingDay) {
    }

    public record Expected(String targetMonth, long predicted, long longTerm, long fixedTotal, String dailyAverage,
                    List<Item> schedule, long anomalyTotal, int observedDays, String coverage, boolean lowConfidence) {
    }

    static BigInteger ceilDiv(BigInteger a, BigInteger b) {
        BigInteger[] qr = a.divideAndRemainder(b);
        return qr[1].signum() > 0 ? qr[0].add(BigInteger.ONE) : qr[0];
    }

    public static Expected compute(LocalDate asOf, int observed, int basisDays, List<Tx> txs) {
        if (observed < 30) {
            throw new IllegalArgumentException("insufficient");
        }
        Map<String, List<Tx>> groups = new LinkedHashMap<>();
        for (Tx t : txs) {
            if ("FIXED".equals(t.expenseType()) && !t.anomaly()) {
                groups.computeIfAbsent(t.normalized(), k -> new ArrayList<>()).add(t);
            }
        }
        List<Map.Entry<String, Item>> items = new ArrayList<>();
        for (Map.Entry<String, List<Tx>> e : groups.entrySet()) {
            Tx latest = e.getValue().stream().max(Comparator.comparing(Tx::date).thenComparingLong(Tx::id)).orElseThrow();
            int day;
            if (latest.billingDay() != null) {
                day = latest.billingDay();
            } else {
                Map<Integer, Integer> counts = new TreeMap<>();
                e.getValue().forEach(t -> counts.merge(t.date().getDayOfMonth(), 1, Integer::sum));
                int top = counts.values().stream().max(Integer::compare).orElseThrow();
                day = counts.entrySet().stream().filter(c -> c.getValue() == top).map(Map.Entry::getKey).min(Integer::compare)
                        .orElseThrow();
            }
            items.add(Map.entry(e.getKey(), new Item(latest.description(), latest.amount(), day)));
        }
        items.sort(Comparator.comparingInt((Map.Entry<String, Item> en) -> en.getValue().billingDay())
                .thenComparing(Map.Entry::getKey));
        BigInteger fixed = BigInteger.ZERO;
        for (Map.Entry<String, Item> en : items) {
            fixed = fixed.add(BigInteger.valueOf(en.getValue().amount()));
        }
        BigInteger variable = BigInteger.ZERO;
        BigInteger anomaly = BigInteger.ZERO;
        int unclassified = 0;
        for (Tx t : txs) {
            if ("VARIABLE".equals(t.expenseType()) && !t.anomaly()) {
                variable = variable.add(BigInteger.valueOf(t.amount()));
            }
            if (t.anomaly()) {
                anomaly = anomaly.add(BigInteger.valueOf(t.amount()));
            }
            if ("UNCLASSIFIED".equals(t.expenseType())) {
                unclassified++;
            }
        }
        BigInteger obs = BigInteger.valueOf(observed);
        int days = asOf.lengthOfMonth();
        long predicted = fixed.add(ceilDiv(variable.multiply(BigInteger.valueOf(days)), obs)).longValueExact();
        long longTerm = fixed.add(ceilDiv(variable.multiply(BigInteger.valueOf(304375)),
                obs.multiply(BigInteger.valueOf(10000)))).longValueExact();
        String daily = new BigDecimal(variable).divide(new BigDecimal(obs), 2, RoundingMode.HALF_UP).toPlainString();
        String coverage = BigDecimal.valueOf(observed).divide(BigDecimal.valueOf(basisDays), 2, RoundingMode.HALF_UP)
                .toPlainString();
        boolean low = (long) observed * 10 < (long) basisDays * 9
                || (!txs.isEmpty() && (long) unclassified * 10 > txs.size());
        List<Item> schedule = items.stream().map(Map.Entry::getValue).toList();
        return new Expected(String.format("%04d-%02d", asOf.getYear(), asOf.getMonthValue()), predicted, longTerm,
                fixed.longValueExact(), daily, schedule, anomaly.longValueExact(), observed, coverage, low);
    }

    /** 이름이 같은 필드만 비교하기 쉽게 맵으로 */
    static Map<String, Object> asMap(Expected e) {
        Map<String, Object> m = new HashMap<>();
        m.put("predicted", e.predicted());
        m.put("longTerm", e.longTerm());
        m.put("fixedTotal", e.fixedTotal());
        m.put("dailyAverage", e.dailyAverage());
        m.put("anomalyTotal", e.anomalyTotal());
        m.put("observedDays", e.observedDays());
        m.put("coverage", e.coverage());
        m.put("lowConfidence", e.lowConfidence());
        m.put("schedule", e.schedule());
        return m;
    }
}
