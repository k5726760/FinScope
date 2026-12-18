package com.soloproject.backend.spending;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.analysis.anomaly.AnomalyBaseline;
import com.soloproject.backend.analysis.forecast.PendingAnalysis;
import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.money.MoneyRounding;
import com.soloproject.backend.ledger.LedgerQueries;
import com.soloproject.backend.ledger.domain.StandardCategories;
import com.soloproject.backend.recovery.AnalysisIntegrityReader;
import com.soloproject.backend.runway.domain.SafeAmount;
import com.soloproject.backend.spending.dto.SpendingAnomalyPage;
import com.soloproject.backend.spending.dto.SpendingSummaryView;

import tools.jackson.databind.json.JsonMapper;

/**
 * 소비 요약·이상 지출 목록 (SPEC §3.G, API §5.6·§5.7, P7-B). 원장 그대로의 집계이며 예측·Analytics를 부르지 않는다.
 * 한 응답의 모든 값은 한 DB 시점에서 나온다(REPEATABLE READ 읽기 전용 트랜잭션). 프로필이 없거나 관측 일수가 적거나 분석이 대기 중이어도
 * {@code 200}이며, 분석 상태는 {@code analysisPending}·{@code analysisIntegrity}로 따로 알린다. 조회는 데이터·버전·이벤트를 바꾸지 않는다.
 */
@Service
public class SpendingService {

    /** 월별 추이 개월 수 (종료 월 포함, P7-B A6) */
    static final int TREND_MONTHS = 6;
    private static final BigInteger MAX_SAFE = BigInteger.valueOf(SafeAmount.MAX_SAFE_INTEGER);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final SpendingQueries queries;
    private final LedgerQueries ledger;
    private final PendingAnalysis pending;
    private final AnalysisIntegrityReader integrity;
    private final AnomalyBaseline baseline;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public SpendingService(SpendingQueries queries, LedgerQueries ledger, PendingAnalysis pending,
                           AnalysisIntegrityReader integrity, AnomalyBaseline baseline, JsonMapper jsonMapper, Clock clock) {
        this.queries = queries;
        this.ledger = ledger;
        this.pending = pending;
        this.integrity = integrity;
        this.baseline = baseline;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(TimeConfig.BUSINESS_ZONE));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SpendingSummaryView summary(long userId, SpendingPeriod period) {
        LocalDate today = today();
        SpendingPeriod.Range range = period.resolve(today);

        BigInteger total = BigInteger.ZERO;
        BigInteger fixed = BigInteger.ZERO;
        BigInteger variable = BigInteger.ZERO;
        BigInteger unclassified = BigInteger.ZERO;
        BigInteger anomaly = BigInteger.ZERO;
        BigInteger income = BigInteger.ZERO;
        int anomalyCount = 0;
        Map<String, BigInteger> byCategory = new TreeMap<>();
        Map<String, Integer> countByCategory = new HashMap<>();
        for (SpendingQueries.Group g : queries.groups(userId, range.from(), range.to())) {
            if ("INCOME".equals(g.txType())) {
                income = income.add(g.amount());
                continue;
            }
            total = total.add(g.amount());
            switch (g.expenseType()) {
                case "FIXED" -> fixed = fixed.add(g.amount());
                case "VARIABLE" -> variable = variable.add(g.amount());
                case "UNCLASSIFIED" -> unclassified = unclassified.add(g.amount());
                // 집계 포함 지출의 expense_type은 CHECK상 NULL일 수 없다. 숨기지 않고 정합성 위반으로 드러낸다
                default -> throw new IllegalStateException("counted expense without expense type");
            }
            if (g.anomaly()) {
                anomaly = anomaly.add(g.amount());
                anomalyCount += g.count();
            }
            byCategory.merge(g.category(), g.amount(), BigInteger::add);
            countByCategory.merge(g.category(), g.count(), Integer::sum);
        }
        if (!fixed.add(variable).add(unclassified).equals(total) || anomaly.compareTo(total) > 0) {
            throw new IllegalStateException("spending summary breakdown does not add up");
        }
        BigInteger net = income.subtract(total);
        for (BigInteger v : List.of(total, income, net.abs())) {
            requireSafe(v);
        }

        List<SpendingSummaryView.CategoryItem> categories = new ArrayList<>();
        BigInteger totalForShare = total;
        byCategory.entrySet().stream()
                .sorted(Map.Entry.<String, BigInteger>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> categories.add(new SpendingSummaryView.CategoryItem(e.getKey(),
                        StandardCategories.displayName(e.getKey()), e.getValue().longValueExact(),
                        share(e.getValue(), totalForShare), countByCategory.get(e.getKey()))));

        int observedDays = ledger.observedDays(userId, range.from(), range.to());
        boolean analysisPending = pending.exists(userId);
        boolean unresolved = integrity.state(userId).analysisUnresolved();
        return new SpendingSummaryView(period.name(), range.from(), range.to(), today, total.longValueExact(),
                fixed.longValueExact(), variable.longValueExact(), unclassified.longValueExact(),
                anomaly.longValueExact(), anomalyCount, income.longValueExact(), net.longValueExact(), categories,
                trend(userId, range.to()), observedDays, Math.toIntExact(range.days()), analysisPending,
                unresolved ? "UNRESOLVED" : "OK", clock.instant());
    }

    /** 종료 월 포함 최근 6개월. 거래가 없는 달은 0원, 종료일이 그 달 말일보다 앞이면(끝나지 않은 달) partial */
    private List<SpendingSummaryView.MonthItem> trend(long userId, LocalDate to) {
        YearMonth last = YearMonth.from(to);
        YearMonth first = last.minusMonths(TREND_MONTHS - 1L);
        Map<YearMonth, BigInteger> sums = new HashMap<>();
        for (SpendingQueries.Month m : queries.monthlySpent(userId, first.atDay(1), to)) {
            sums.put(m.month(), m.amount());
        }
        List<SpendingSummaryView.MonthItem> out = new ArrayList<>();
        for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1)) {
            BigInteger v = sums.getOrDefault(m, BigInteger.ZERO);
            requireSafe(v);
            out.add(new SpendingSummaryView.MonthItem(m.toString(), v.longValueExact(),
                    m.equals(last) && to.isBefore(last.atEndOfMonth())));
        }
        return out;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SpendingAnomalyPage anomalies(long userId, SpendingPeriod period, int limit, String cursor) {
        SpendingCursor.Key after = SpendingCursor.decode(jsonMapper, cursor);
        SpendingPeriod.Range range = period.resolve(today());
        List<SpendingQueries.AnomalyRow> rows = queries.anomalies(userId, range.from(), range.to(),
                after == null ? null : after.transactedOn(), after == null ? null : after.id(), limit + 1);
        boolean hasNext = rows.size() > limit;
        List<SpendingQueries.AnomalyRow> page = hasNext ? rows.subList(0, limit) : rows;
        String next = hasNext ? SpendingCursor.encode(jsonMapper, page.getLast().transactedOn(), page.getLast().id()) : null;

        boolean analysisPending = pending.exists(userId);
        boolean unresolved = integrity.state(userId).analysisUnresolved();
        Map<Long, AnomalyBaseline.Result> baselines = baseline.compute(userId, page.stream()
                .map(r -> new AnomalyBaseline.Target(r.id(), r.transactedOn(), r.category(), r.amount(), r.reason(), r.score()))
                .toList(), analysisPending, unresolved);
        List<SpendingAnomalyPage.Item> items = page.stream().map(r -> {
            AnomalyBaseline.Result b = baselines.get(r.id());
            return new SpendingAnomalyPage.Item(r.id(), r.transactedOn(), r.description(), r.category(),
                    StandardCategories.displayName(r.category()), r.amount(), b.status().name(),
                    b.average() == null ? null : b.average().toPlainString(), b.excess(), b.size());
        }).toList();
        return new SpendingAnomalyPage(period.name(), range.from(), range.to(), items, next, hasNext, analysisPending,
                unresolved ? "UNRESOLVED" : "OK");
    }

    /** 백분율 표시값 (소수 2자리, {@link MoneyRounding#DECIMAL_DISPLAY}). 다시 계산에 쓰지 않는다 */
    static String share(BigInteger part, BigInteger total) {
        if (total.signum() == 0) {
            return "0.00";
        }
        return new BigDecimal(part).multiply(HUNDRED)
                .divide(new BigDecimal(total), 2, MoneyRounding.DECIMAL_DISPLAY).toPlainString();
    }

    private static void requireSafe(BigInteger v) {
        if (v.abs().compareTo(MAX_SAFE) > 0) {
            throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE);
        }
    }
}
