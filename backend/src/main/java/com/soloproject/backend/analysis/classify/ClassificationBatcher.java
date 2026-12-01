package com.soloproject.backend.analysis.classify;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

import com.soloproject.backend.analysis.classify.ClassificationInput.Row;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;

/**
 * CLASSIFY 분할 (P5 5-4, 순수 Java). 나눠 보내도 한 번에 보낸 것과 같은 결과가 나오게 만든다.
 * <p>
 * Python 분류(P4 {@code classification.py})에서 대상 X의 결과는 <b>같은 정규화 가맹점의 X 달과 직전 2개월(창)</b>의 거래에만
 * 의존한다(pool = history ∪ targets, 분류값·확정 여부는 보지 않음). 그래서
 * <ol>
 *   <li>단위 = (가맹점, 대상 달) 버킷. 버킷의 대상이 많으면 대상만 나누고, 나눈 조각마다 창 전체를 그대로 붙인다.</li>
 *   <li>요청 = 단위들의 대상 ∪ 각 단위 창. 창에 있는 거래가 다른 요청의 대상이어도 이 요청에서는 이력으로 들어간다.</li>
 *   <li>각 대상은 정확히 한 요청에만 대상이고, 그 요청에는 그 대상의 창이 빠짐없이 있다 → 단일 요청과 결과가 같다.</li>
 * </ol>
 * 한 대상의 창 자체가 pool 한도보다 크면 결과를 바꾸지 않고는 나눌 수 없으므로 {@link TooLargeException}을 던진다(잘라내지 않음).
 */
public final class ClassificationBatcher {

    /** 창 하나가 요청 한도보다 커서 안전하게 나눌 수 없다 (값·설명은 담지 않음) */
    public static final class TooLargeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooLargeException(int window, int limit) {
            super("classification window " + window + " exceeds max pool " + limit);
        }
    }

    /** 분할 결과 */
    public record Batches(List<ClassificationRequest> requests, int bucketCount, int maxPool) {
    }

    private record Bucket(String description, YearMonth month) {
    }

    private record Unit(List<Row> targets, List<Row> window) {
    }

    private final ClassificationConfig.Limits limits;

    public ClassificationBatcher(ClassificationConfig.Limits limits) {
        this.limits = limits;
    }

    /**
     * @param targets 분류 대상 (사용자 확정 제외)
     * @param pool    대상들의 창에 있는 모든 분류 적격 거래 (대상·사용자 확정 거래 포함)
     */
    public Batches split(List<Row> targets, List<Row> pool, LocalDate asOfDate, long ledgerVersion,
                         Supplier<String> requestIds) {
        Map<Bucket, List<Row>> buckets = new TreeMap<>(Comparator.comparing(Bucket::description)
                .thenComparing(Bucket::month));
        for (Row t : targets) {
            buckets.computeIfAbsent(new Bucket(t.normalizedDescription(), t.month()), k -> new ArrayList<>()).add(t);
        }
        Map<String, List<Row>> poolByDescription = new HashMap<>();
        for (Row r : pool) {
            poolByDescription.computeIfAbsent(r.normalizedDescription(), k -> new ArrayList<>()).add(r);
        }

        List<Unit> units = new ArrayList<>();
        for (Map.Entry<Bucket, List<Row>> e : buckets.entrySet()) {
            Bucket b = e.getKey();
            List<Row> window = poolByDescription.getOrDefault(b.description(), List.of()).stream()
                    .filter(r -> !r.month().isBefore(b.month().minusMonths(2)) && !r.month().isAfter(b.month()))
                    .sorted(Comparator.comparingLong(Row::id)).toList();
            if (window.size() > limits.maxPoolPerRequest()) {
                throw new TooLargeException(window.size(), limits.maxPoolPerRequest());
            }
            List<Row> sorted = e.getValue().stream().sorted(Comparator.comparingLong(Row::id)).toList();
            for (int i = 0; i < sorted.size(); i += limits.maxTargetsPerRequest()) {
                units.add(new Unit(sorted.subList(i, Math.min(sorted.size(), i + limits.maxTargetsPerRequest())),
                        window));
            }
        }

        List<ClassificationRequest> requests = new ArrayList<>();
        Map<Long, Row> reqTargets = new TreeMap<>();
        Map<Long, Row> reqPool = new TreeMap<>();
        int maxPool = 0;
        for (Unit u : units) {
            Map<Long, Row> curTargets = reqTargets;
            Map<Long, Row> curPool = reqPool;
            long nextTargets = curTargets.size() + u.targets().stream().filter(r -> !curTargets.containsKey(r.id())).count();
            long nextPool = curPool.size() + u.window().stream().filter(r -> !curPool.containsKey(r.id())).count();
            if (!reqTargets.isEmpty() && (nextTargets > limits.maxTargetsPerRequest()
                    || nextPool > limits.maxPoolPerRequest())) {
                maxPool = Math.max(maxPool, reqPool.size());
                requests.add(request(reqTargets, reqPool, asOfDate, ledgerVersion, requestIds.get()));
                reqTargets = new TreeMap<>();
                reqPool = new TreeMap<>();
            }
            for (Row r : u.targets()) {
                reqTargets.put(r.id(), r);
            }
            for (Row r : u.window()) {
                reqPool.put(r.id(), r);
            }
        }
        if (!reqTargets.isEmpty()) {
            maxPool = Math.max(maxPool, reqPool.size());
            requests.add(request(reqTargets, reqPool, asOfDate, ledgerVersion, requestIds.get()));
        }
        return new Batches(requests, buckets.size(), maxPool);
    }

    private static ClassificationRequest request(Map<Long, Row> targets, Map<Long, Row> pool, LocalDate asOfDate,
                                                 long ledgerVersion, String requestId) {
        List<ClassificationRequest.Target> t = new ArrayList<>();
        for (Row r : targets.values()) {
            t.add(new ClassificationRequest.Target(r.id(), r.version(), r.transactedOn(), r.normalizedDescription(),
                    r.category(), r.amountKrw(), false));
        }
        List<ClassificationRequest.HistoryItem> h = new ArrayList<>();
        for (Row r : pool.values()) {
            if (!targets.containsKey(r.id())) {   // 대상과 이력에 같은 id를 넣지 않는다
                h.add(new ClassificationRequest.HistoryItem(r.id(), r.transactedOn(), r.normalizedDescription(),
                        r.category(), r.amountKrw()));
            }
        }
        return new ClassificationRequest(requestId, asOfDate, ledgerVersion, t, h);
    }
}
