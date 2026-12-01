package com.soloproject.backend.analysis.anomaly;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Row;
import com.soloproject.backend.analysis.anomaly.AnomalyInputReader.Interval;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;

/**
 * 대상별 기준 분포 건수 n(t), BASELINE_TOO_LARGE 구분, 분할 요청 생성 (P5 5-5 K5·K6, SPEC §3.C, API §7.4). DB·HTTP 없음.
 * <p>
 * <b>n(t)</b>: 같은 카테고리, 거래일 [minus12(t), t − 1]의 적격 행 수(같은 날·미래·자기 자신 제외, 다른 대상 포함). pool은
 * 카테고리별 (날짜, id) 정렬 후 이분 탐색으로 센다.
 * <p>
 * <b>동등성 조건</b>: 각 대상은 정확히 한 요청의 targets에 들어가고, 그 요청의 targets ∪ baseline에는 그 대상 창의 적격 행이
 * 모두 있다. Python은 targets ∪ baseline(id 기준)을 pool로 보고 대상마다 카테고리·날짜로 다시 거르므로 결과가 단일 요청과
 * 같다. baseline에서는 같은 요청의 대상을 뺀다(중복 전송 없음, 배열 한도 절약).
 * <p>
 * <b>분할</b>: 카테고리별로 대상을 (날짜, id) 순으로 이어 붙여 묶음을 만들고, 묶음의 baseline은 대상 창들의 합집합(떨어진 구간
 * 사이의 행은 넣지 않음) − 묶음 대상이다. targets·baseline 배열·Σn(t) 중 하나라도 한도를 넘기 직전에 끊는다. 작은 묶음들은
 * 실제 합친 크기로 다시 검사해 한 요청에 채운다. 대상 하나도 한도에 안 들어가면(시험용 작은 한도) {@link TooLargeException}.
 */
public class AnomalyBatcher {

    private final AnomalyConfig.Limits limits;

    public AnomalyBatcher(AnomalyConfig.Limits limits) {
        this.limits = limits;
    }

    /** 대상 하나가 한도 안에 들어가지 않는다 (운영 한도에서는 n(t) ≤ 5,000이면 생기지 않는다) */
    public static final class TooLargeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooLargeException() {
            super("a single target does not fit the request limits");
        }
    }

    /** 분할 결과 */
    public record Batches(Map<Long, Integer> sampleSizes, Set<Long> tooLarge, List<AnomalyDetectionRequest> requests,
                          int maxTargets, int maxBaseline, long maxWork, long totalWork) {
    }

    /** 카테고리 하나의 pool: (날짜, id) 정렬 */
    private record CategoryPool(List<Row> rows, LocalDate[] dates) {

        static CategoryPool of(List<Row> rows) {
            List<Row> sorted = new ArrayList<>(rows);
            sorted.sort(Comparator.comparing(Row::transactedOn).thenComparingLong(Row::id));
            LocalDate[] dates = sorted.stream().map(Row::transactedOn).toArray(LocalDate[]::new);
            return new CategoryPool(sorted, dates);
        }

        /** 날짜 ≥ d인 첫 위치 */
        int lowerBound(LocalDate d) {
            int lo = 0;
            int hi = dates.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (dates[mid].isBefore(d)) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        /** [from, to] 안의 행 수 */
        int count(Interval i) {
            return i.from().isAfter(i.to()) ? 0 : lowerBound(i.to().plusDays(1)) - lowerBound(i.from());
        }

        List<Row> rows(Interval i) {
            return i.from().isAfter(i.to()) ? List.of() : rows.subList(lowerBound(i.from()), lowerBound(i.to().plusDays(1)));
        }
    }

    /** 카테고리 안의 연속 대상 묶음 */
    private record Chunk(List<Row> targets, Set<Long> baseline, long work) {
    }

    static Interval window(LocalDate x) {
        return new Interval(AnomalyInputReader.windowStart(x), x.minusDays(1));
    }

    /**
     * @param targets 판정 대상 (pool에도 있어야 한다)
     * @param pool    대상 창들의 합집합 안의 적격 행 전체 (대상 포함)
     */
    public Batches split(List<Row> targets, List<Row> pool, LocalDate asOf, long ledgerVersion,
                         Supplier<String> requestIds) {
        Map<Long, Row> poolById = new HashMap<>();
        Map<String, List<Row>> byCategory = new TreeMap<>();
        for (Row r : pool) {
            if (poolById.put(r.id(), r) == null) {
                byCategory.computeIfAbsent(r.category(), c -> new ArrayList<>()).add(r);
            }
        }
        Map<String, CategoryPool> pools = new TreeMap<>();
        byCategory.forEach((c, rows) -> pools.put(c, CategoryPool.of(rows)));

        Map<String, List<Row>> targetsByCategory = new TreeMap<>();
        Set<Long> seen = new java.util.HashSet<>();
        for (Row t : targets) {
            if (!poolById.containsKey(t.id())) {
                throw new IllegalArgumentException("target must be in the pool");
            }
            if (seen.add(t.id())) {
                targetsByCategory.computeIfAbsent(t.category(), c -> new ArrayList<>()).add(t);
            }
        }
        Map<Long, Integer> sampleSizes = new TreeMap<>();
        Set<Long> tooLarge = new TreeSet<>();
        List<Chunk> chunks = new ArrayList<>();
        long totalWork = 0;
        for (Map.Entry<String, List<Row>> e : targetsByCategory.entrySet()) {
            CategoryPool cp = pools.get(e.getKey());
            List<Row> sorted = new ArrayList<>(e.getValue());
            sorted.sort(Comparator.comparing(Row::transactedOn).thenComparingLong(Row::id));
            List<Row> judged = new ArrayList<>();
            for (Row t : sorted) {
                int n = cp.count(window(t.transactedOn()));
                sampleSizes.put(t.id(), n);
                if (n > AnomalyConfig.BASELINE_TOO_LARGE_ABOVE) {
                    tooLarge.add(t.id());   // 기준 분포를 자르지 않는다: 보내지 않고 Core가 BASELINE_TOO_LARGE로 정한다
                } else {
                    judged.add(t);
                    totalWork += n;
                }
            }
            chunks.addAll(chunk(judged, cp, sampleSizes));
        }
        List<AnomalyDetectionRequest> requests = pack(chunks, poolById, asOf, ledgerVersion, requestIds);
        int maxT = 0;
        int maxB = 0;
        long maxW = 0;
        for (AnomalyDetectionRequest r : requests) {
            maxT = Math.max(maxT, r.targets().size());
            maxB = Math.max(maxB, r.baseline().size());
            long w = 0;
            for (AnomalyDetectionRequest.Target t : r.targets()) {
                w += sampleSizes.get(t.transactionId());
            }
            maxW = Math.max(maxW, w);
        }
        return new Batches(sampleSizes, tooLarge, requests, maxT, maxB, maxW, totalWork);
    }

    // ------------------------------------------------------------------ 카테고리 안 묶음

    private List<Chunk> chunk(List<Row> sorted, CategoryPool cp, Map<Long, Integer> n) {
        List<Chunk> out = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            List<Row> members = new ArrayList<>();
            List<Interval> union = new ArrayList<>();
            long work = 0;
            int j = i;
            while (j < sorted.size()) {
                Row t = sorted.get(j);
                List<Interval> nextUnion = AnomalyInputReader.merge(append(union, window(t.transactedOn())));
                List<Row> nextMembers = append(members, t);
                long nextWork = work + n.get(t.id());
                int baseline = baselineSize(cp, nextUnion, nextMembers);
                boolean fits = nextMembers.size() <= limits.maxTargetsPerRequest()
                        && baseline <= limits.maxBaselinePerRequest() && nextWork <= limits.maxWorkPerRequest();
                if (!fits) {
                    if (members.isEmpty()) {
                        throw new TooLargeException();
                    }
                    break;
                }
                members = nextMembers;
                union = nextUnion;
                work = nextWork;
                j++;
            }
            out.add(new Chunk(members, baselineIds(cp, union, members), work));
            i = j;
        }
        return out;
    }

    private static <T> List<T> append(List<T> list, T item) {
        List<T> out = new ArrayList<>(list.size() + 1);
        out.addAll(list);
        out.add(item);
        return out;
    }

    private static int baselineSize(CategoryPool cp, List<Interval> union, List<Row> members) {
        int rows = 0;
        for (Interval i : union) {
            rows += cp.count(i);
        }
        for (Row m : members) {
            if (inAny(union, m.transactedOn())) {
                rows--;   // 같은 요청의 대상은 baseline 배열에 넣지 않는다 (Python이 targets를 pool에 넣는다)
            }
        }
        return rows;
    }

    private static Set<Long> baselineIds(CategoryPool cp, List<Interval> union, List<Row> members) {
        Set<Long> memberIds = new java.util.HashSet<>();
        members.forEach(m -> memberIds.add(m.id()));
        Set<Long> out = new TreeSet<>();
        for (Interval i : union) {
            for (Row r : cp.rows(i)) {
                if (!memberIds.contains(r.id())) {
                    out.add(r.id());
                }
            }
        }
        return out;
    }

    private static boolean inAny(List<Interval> union, LocalDate d) {
        for (Interval i : union) {
            if (!d.isBefore(i.from()) && !d.isAfter(i.to())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 요청으로 채우기

    private List<AnomalyDetectionRequest> pack(List<Chunk> chunks, Map<Long, Row> poolById, LocalDate asOf,
                                               long ledgerVersion, Supplier<String> requestIds) {
        List<AnomalyDetectionRequest> out = new ArrayList<>();
        List<Row> curTargets = new ArrayList<>();
        Set<Long> curTargetIds = new LinkedHashSet<>();
        Set<Long> curBaseline = new TreeSet<>();
        long curWork = 0;
        for (Chunk c : chunks) {
            Set<Long> ids = new java.util.HashSet<>(curTargetIds);
            for (Row t : c.targets()) {
                ids.add(t.id());
            }
            Set<Long> merged = new TreeSet<>(curBaseline);
            merged.addAll(c.baseline());
            merged.removeAll(ids);
            boolean fits = curTargets.size() + c.targets().size() <= limits.maxTargetsPerRequest()
                    && merged.size() <= limits.maxBaselinePerRequest() && curWork + c.work() <= limits.maxWorkPerRequest();
            if (!fits && !curTargets.isEmpty()) {
                out.add(request(curTargets, curBaseline, poolById, asOf, ledgerVersion, requestIds));
                curTargets.clear();
                curTargetIds.clear();
                curWork = 0;
                merged = new TreeSet<>(c.baseline());   // 묶음 하나는 그 자체로 한도 안이다(chunk에서 보장)
            }
            curTargets.addAll(c.targets());
            for (Row t : c.targets()) {
                curTargetIds.add(t.id());
            }
            merged.removeAll(curTargetIds);
            curBaseline = merged;
            curWork += c.work();
        }
        if (!curTargets.isEmpty()) {
            out.add(request(curTargets, curBaseline, poolById, asOf, ledgerVersion, requestIds));
        }
        return out;
    }

    private static AnomalyDetectionRequest request(List<Row> targets, Set<Long> baseline, Map<Long, Row> poolById,
                                                   LocalDate asOf, long ledgerVersion, Supplier<String> requestIds) {
        List<AnomalyDetectionRequest.Target> ts = targets.stream()
                .sorted(Comparator.comparingLong(Row::id))
                .map(t -> new AnomalyDetectionRequest.Target(t.id(), t.version(), t.transactedOn(), t.category(),
                        t.amountKrw()))
                .toList();
        List<AnomalyDetectionRequest.BaselineItem> bs = baseline.stream().map(poolById::get)
                .map(r -> new AnomalyDetectionRequest.BaselineItem(r.id(), r.transactedOn(), r.category(), r.amountKrw()))
                .toList();
        return new AnomalyDetectionRequest(requestIds.get(), asOf, ledgerVersion, ts, bs);
    }
}
