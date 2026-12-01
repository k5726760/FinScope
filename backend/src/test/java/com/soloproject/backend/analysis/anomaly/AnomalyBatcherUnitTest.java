package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Row;
import com.soloproject.backend.analytics.client.dto.AnomalyDetectionRequest;

/**
 * n(t)·BASELINE_TOO_LARGE·분할 규칙 (DB·HTTP 없음, P5 K5·K6). 동등성 조건을 구조로 확인한다: 각 대상은 정확히 한 요청의 대상이고,
 * 그 요청의 targets ∪ baseline에 그 대상 창(같은 카테고리, [minus12(t), t − 1])의 적격 행이 모두 있으며, 그 수가 n(t)다.
 * 실제 Python 결과 비교는 측정 테스트에서 한다.
 */
class AnomalyBatcherUnitTest {

    private long seq = 1;

    private Row row(String date, String category) {
        return row(LocalDate.parse(date), category, 1000 + seq);
    }

    private Row row(LocalDate date, String category, long amount) {
        return new Row(seq++, 0, date, category, amount, false, null, null, null);
    }

    private static AnomalyBatcher.Batches split(List<Row> targets, List<Row> pool, int maxT, int maxB, long maxW) {
        AtomicInteger n = new AtomicInteger();
        return new AnomalyBatcher(new AnomalyConfig.Limits(maxT, maxB, maxW)).split(targets, pool,
                LocalDate.of(2026, 11, 26), 7, () -> "r" + n.incrementAndGet());
    }

    /** 대상 t의 기준 분포 (브루트 포스) */
    private static Set<Long> window(Row t, List<Row> pool) {
        LocalDate from = t.transactedOn().minusYears(1);   // 운영 코드와 독립인 기대값
        Set<Long> out = new HashSet<>();
        for (Row p : pool) {
            if (p.category().equals(t.category()) && !p.transactedOn().isBefore(from)
                    && p.transactedOn().isBefore(t.transactedOn()) && p.id() != t.id()) {
                out.add(p.id());
            }
        }
        return out;
    }

    private static void assertEquivalent(List<Row> targets, List<Row> pool, AnomalyBatcher.Batches b, int maxT,
                                         int maxB, long maxW) {
        Set<Long> seen = new HashSet<>();
        for (AnomalyDetectionRequest r : b.requests()) {
            Set<Long> targetIds = new HashSet<>();
            Set<Long> all = new HashSet<>();
            r.targets().forEach(t -> { targetIds.add(t.transactionId()); all.add(t.transactionId()); });
            Set<Long> baselineIds = new HashSet<>();
            for (AnomalyDetectionRequest.BaselineItem item : r.baseline()) {
                assertThat(baselineIds.add(item.transactionId())).as("no duplicate baseline id").isTrue();
                assertThat(targetIds).as("baseline does not repeat a target").doesNotContain(item.transactionId());
                all.add(item.transactionId());
            }
            long work = 0;
            for (AnomalyDetectionRequest.Target t : r.targets()) {
                assertThat(seen.add(t.transactionId())).as("target judged once").isTrue();
                Row tr = pool.stream().filter(p -> p.id() == t.transactionId()).findFirst().orElseThrow();
                Set<Long> w = window(tr, pool);
                assertThat(all).as("full window of %d", t.transactionId()).containsAll(w);
                assertThat(b.sampleSizes().get(t.transactionId())).isEqualTo(w.size());
                work += w.size();
            }
            assertThat(r.targets()).hasSizeLessThanOrEqualTo(maxT);
            assertThat(r.baseline()).hasSizeLessThanOrEqualTo(maxB);
            assertThat(work).isLessThanOrEqualTo(maxW);
            assertThat(r.ledgerVersion()).isEqualTo(7);
        }
        Set<Long> expected = new HashSet<>();
        targets.stream().filter(t -> !b.tooLarge().contains(t.id())).forEach(t -> expected.add(t.id()));
        assertThat(seen).isEqualTo(expected);
        for (Row t : targets) {
            assertThat(b.sampleSizes().get(t.id())).isEqualTo(window(t, pool).size());
        }
    }

    @Test
    void sampleSizeExcludesSameDayFutureSelfAndOtherCategoriesButIncludesOtherTargets() {
        Row t = row("2019-06-15", "Food");
        Row sameDay = row("2019-06-15", "Food");
        Row future = row("2019-06-16", "Food");
        Row other = row("2019-06-01", "Shop");
        Row first = row("2018-06-15", "Food");     // 경계 포함
        Row tooOld = row("2018-06-14", "Food");
        Row otherTarget = row("2019-01-10", "Food");
        List<Row> pool = List.of(t, sameDay, future, other, first, tooOld, otherTarget);
        AnomalyBatcher.Batches b = split(List.of(t, otherTarget), pool, 200, 5000, 200_000);
        assertThat(b.sampleSizes().get(t.id())).isEqualTo(2);   // first + otherTarget
        assertEquivalent(List.of(t, otherTarget), pool, b, 200, 5000, 200_000);
        // 같은 요청이면 다른 대상은 baseline 배열이 아니라 targets로만 보낸다
        assertThat(b.requests()).hasSize(1);
        assertThat(b.requests().getFirst().baseline()).extracting(AnomalyDetectionRequest.BaselineItem::transactionId)
                .containsExactlyInAnyOrder(first.id(), tooOld.id());   // tooOld는 otherTarget(2019-01-10)의 창 안
    }

    @Test
    void baselineTooLargeBoundaryIsFiveThousandAndOne() {
        for (int size : new int[] {5000, 5001}) {
            List<Row> pool = new ArrayList<>();
            LocalDate start = LocalDate.parse("2018-06-15");
            for (int i = 0; i < size; i++) {
                pool.add(row(start.plusDays(i % 365), "Food", 100 + i));
            }
            Row t = row(LocalDate.parse("2019-06-15"), "Food", 9999);
            pool.add(t);
            AnomalyBatcher.Batches b = split(List.of(t), pool, 200, 5000, 200_000);
            assertThat(b.sampleSizes().get(t.id())).isEqualTo(size);
            if (size == 5000) {
                assertThat(b.tooLarge()).isEmpty();
                assertThat(b.requests()).hasSize(1);
                assertThat(b.requests().getFirst().baseline()).hasSize(5000);   // 자르지 않는다
            } else {
                assertThat(b.tooLarge()).containsExactly(t.id());
                assertThat(b.requests()).isEmpty();
            }
        }
    }

    @Test
    void aTooLargeTargetIsNotSentButStaysInTheBaselineOfOthers() {
        List<Row> pool = new ArrayList<>();
        for (int i = 0; i < 5001; i++) {
            pool.add(row(LocalDate.parse("2018-07-01").plusDays(i % 300), "Food", 100 + i));
        }
        Row big = row(LocalDate.parse("2019-06-15"), "Food", 50);   // 창 안 5,001건
        Row later = row(LocalDate.parse("2020-06-10"), "Food", 70); // 창 [2019-06-10, 2020-06-09]: big만 들어감
        pool.add(big);
        pool.add(later);
        AnomalyBatcher.Batches b = split(List.of(big, later), pool, 200, 5000, 200_000);
        assertThat(b.tooLarge()).containsExactly(big.id());
        assertThat(b.sampleSizes().get(later.id())).isEqualTo(1);
        assertThat(b.requests().getFirst().baseline()).extracting(AnomalyDetectionRequest.BaselineItem::transactionId)
                .containsExactly(big.id());
        assertEquivalent(List.of(big, later), pool, b, 200, 5000, 200_000);
    }

    @Test
    void targetLimitTwoHundredAndTwoHundredOne() {
        for (int count : new int[] {200, 201}) {
            List<Row> pool = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                pool.add(row(LocalDate.parse("2019-01-01").plusDays(i), "Food", 100 + i));
            }
            AnomalyBatcher.Batches b = split(pool, pool, 200, 5000, 200_000);
            assertThat(b.requests()).hasSize(count == 200 ? 1 : 2);
            assertEquivalent(pool, pool, b, 200, 5000, 200_000);
        }
    }

    @Test
    void unionOverTheBaselineLimitIsSplitAndEveryChunkKeepsEachTargetsFullWindow() {
        List<Row> pool = new ArrayList<>();
        for (int i = 0; i < 900; i++) {
            pool.add(row(LocalDate.parse("2018-01-01").plusDays(i), "Food", 100 + i));
        }
        List<Row> targets = new ArrayList<>();
        for (int i = 500; i < 900; i += 3) {
            targets.add(pool.get(i));   // 드문 대상: 묶음이 커질수록 대상이 아닌 baseline 행이 늘어난다
        }
        AnomalyBatcher.Batches b = split(targets, pool, 200, 400, 1_000_000);   // 각 창 = 365, 합집합은 400 초과
        assertThat(b.requests().size()).isGreaterThan(5);
        assertEquivalent(targets, pool, b, 200, 400, 1_000_000);
    }

    @Test
    void workLimitSplitsRequestsWhileASingleTargetAlwaysFits() {
        List<Row> pool = new ArrayList<>();
        for (int i = 0; i < 700; i++) {
            pool.add(row(LocalDate.parse("2018-01-01").plusDays(i), "Food", 100 + i));
        }
        List<Row> targets = pool.subList(400, 700);
        AnomalyBatcher.Batches b = split(targets, pool, 200, 5000, 3000);
        assertThat(b.maxWork()).isLessThanOrEqualTo(3000);
        assertThat(b.requests().size()).isGreaterThanOrEqualTo(30);
        assertEquivalent(targets, pool, b, 200, 5000, 3000);
        // 시험용 한도가 대상 하나의 창보다 작으면 BASELINE_TOO_LARGE가 아니라 이벤트 실패(INPUT_TOO_LARGE)로 처리한다
        assertThatThrownBy(() -> split(targets, pool, 200, 5000, 100)).isInstanceOf(AnomalyBatcher.TooLargeException.class);
        assertThatThrownBy(() -> split(targets, pool, 200, 100, 1_000_000))
                .isInstanceOf(AnomalyBatcher.TooLargeException.class);
    }

    @Test
    void separatedTargetsDoNotPullRowsFromTheGapBetweenTheirWindows() {
        List<Row> pool = new ArrayList<>();
        Row early = row("2016-03-10", "Food");
        Row late = row("2019-03-10", "Food");
        Row inEarly = row("2015-12-01", "Food");
        Row gap = row("2017-06-01", "Food");         // 두 창 사이 (어느 대상의 기준 분포도 아님)
        Row inLate = row("2018-12-01", "Food");
        pool.addAll(List.of(early, late, inEarly, gap, inLate));
        AnomalyBatcher.Batches b = split(List.of(early, late), pool, 200, 5000, 200_000);
        assertThat(b.requests()).hasSize(1);
        assertThat(b.requests().getFirst().baseline()).extracting(AnomalyDetectionRequest.BaselineItem::transactionId)
                .containsExactlyInAnyOrder(inEarly.id(), inLate.id());
    }

    @Test
    void sameDayTargetsAndManyCategoriesAreEquivalentAndInputOrderDoesNotMatter() {
        Random rnd = new Random(42);
        List<Row> pool = new ArrayList<>();
        String[] cats = {"Food", "Shop", "Gas", "Fun", "Bar"};
        for (int i = 0; i < 1500; i++) {
            LocalDate day = LocalDate.parse("2017-01-01").plusDays(rnd.nextInt(900));
            pool.add(row(day, cats[rnd.nextInt(cats.length)], 100 + rnd.nextInt(90000)));
        }
        for (int i = 0; i < 20; i++) {
            pool.add(row(LocalDate.parse("2018-05-05"), "Food", 100 + i));   // 같은 날 다수
        }
        List<Row> targets = pool.stream().filter(r -> rnd.nextInt(3) == 0 || r.transactedOn().equals(LocalDate.parse("2018-05-05")))
                .toList();
        int mw = targets.stream().mapToInt(t -> window(t, pool).size()).max().orElseThrow();   // 가장 큰 창
        for (long[] lim : new long[][] {{1, mw, mw}, {7, mw + 40, mw * 8L}, {50, mw * 3, mw * 60L}, {200, 5000, 200_000}}) {
            AnomalyBatcher.Batches b = split(targets, pool, (int) lim[0], (int) lim[1], lim[2]);
            assertEquivalent(targets, pool, b, (int) lim[0], (int) lim[1], lim[2]);
            List<Row> shuffledPool = new ArrayList<>(pool);
            Collections.shuffle(shuffledPool, new Random(7));
            List<Row> shuffledTargets = new ArrayList<>(targets);
            Collections.shuffle(shuffledTargets, new Random(9));
            assertThat(split(shuffledTargets, shuffledPool, (int) lim[0], (int) lim[1], lim[2]).requests())
                    .isEqualTo(b.requests());
        }
    }

    @Test
    void leapDayTargetWindowStartsOnTheClampedDay() {
        Row t = row("2020-02-29", "Food");
        Row edge = row("2019-02-28", "Food");      // minus12(2020-02-29) = 2019-02-28 (포함)
        Row before = row("2019-02-27", "Food");
        List<Row> pool = List.of(t, edge, before);
        AnomalyBatcher.Batches b = split(List.of(t), pool, 200, 5000, 200_000);
        assertThat(b.sampleSizes().get(t.id())).isEqualTo(1);
        assertThat(b.requests().getFirst().baseline()).extracting(AnomalyDetectionRequest.BaselineItem::transactionId)
                .containsExactly(edge.id());
    }

    @Test
    void noTargetsMeansNoRequests() {
        AnomalyBatcher.Batches b = split(List.of(), List.of(), 200, 5000, 200_000);
        assertThat(b.requests()).isEmpty();
        assertThat(b.totalWork()).isZero();
    }
}
