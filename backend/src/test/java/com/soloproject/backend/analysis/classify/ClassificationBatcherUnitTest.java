package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.classify.ClassificationInput.Row;
import com.soloproject.backend.analytics.client.dto.ClassificationRequest;

/**
 * 분할 규칙 (DB·HTTP 없음). 동등성 조건을 구조로 확인한다: 각 대상은 정확히 한 요청의 대상이고, 그 요청에는 그 대상의 창
 * (같은 가맹점, 그 달과 직전 2개월)의 적격 거래가 모두 있다. 실제 Python 결과 비교는 측정 테스트에서 한다.
 */
class ClassificationBatcherUnitTest {

    private static long seq = 1;

    private static Row row(String date, String desc, boolean overridden) {
        return new Row(seq++, 0, LocalDate.parse(date), desc, "Music", 1000, overridden, "UNCLASSIFIED", null, null,
                false, false, null);
    }

    private static ClassificationBatcher.Batches split(List<Row> targets, List<Row> pool, int maxT, int maxP) {
        AtomicInteger n = new AtomicInteger();
        return new ClassificationBatcher(new ClassificationConfig.Limits(maxT, maxP)).split(targets, pool,
                LocalDate.of(2026, 11, 26), 7, () -> "r" + n.incrementAndGet());
    }

    /** 동등성 조건 검사 */
    private static void assertEquivalent(List<Row> targets, List<Row> pool, List<ClassificationRequest> requests) {
        Set<Long> seenTargets = new HashSet<>();
        for (ClassificationRequest r : requests) {
            Set<Long> inRequest = new HashSet<>();
            Set<Long> targetIds = new HashSet<>();
            r.targets().forEach(t -> { inRequest.add(t.transactionId()); targetIds.add(t.transactionId()); });
            for (ClassificationRequest.HistoryItem h : r.history()) {
                assertThat(targetIds).as("history must not repeat a target id").doesNotContain(h.transactionId());
                inRequest.add(h.transactionId());
            }
            for (ClassificationRequest.Target t : r.targets()) {
                assertThat(seenTargets.add(t.transactionId())).as("target once").isTrue();
                assertThat(t.isUserOverridden()).isFalse();
                YearMonth m = YearMonth.from(t.transactedOn());
                for (Row p : pool) {
                    YearMonth pm = p.month();
                    if (p.normalizedDescription().equals(t.normalizedDescription()) && !pm.isBefore(m.minusMonths(2))
                            && !pm.isAfter(m)) {
                        assertThat(inRequest).as("window row %d for target %d", p.id(), t.transactionId())
                                .contains(p.id());
                    }
                }
            }
            assertThat(r.ledgerVersion()).isEqualTo(7);
        }
        assertThat(seenTargets).containsExactlyInAnyOrderElementsOf(targets.stream().map(Row::id).toList());
    }

    @Test
    void windowIsTheSameMonthAndThePreviousTwoMonthsIncludingTheYearBoundary() {
        Row nov = row("2018-11-30", "spotify", false);
        Row dec = row("2018-12-01", "spotify", true);   // 사용자 확정: 대상이 아니라 이력
        Row oct = row("2018-10-31", "spotify", false);  // 창 밖
        Row janOther = row("2019-01-15", "spotify", false);
        Row jan = row("2019-01-09", "spotify", false);
        Row febOut = row("2019-02-01", "spotify", false);
        List<Row> pool = List.of(oct, nov, dec, jan, janOther, febOut);
        ClassificationBatcher.Batches b = split(List.of(jan), pool, 10, 10);

        ClassificationRequest r = b.requests().getFirst();
        assertThat(r.targets()).extracting(ClassificationRequest.Target::transactionId).containsExactly(jan.id());
        assertThat(r.history()).extracting(ClassificationRequest.HistoryItem::transactionId)
                .containsExactlyInAnyOrder(nov.id(), dec.id(), janOther.id());   // 같은 달 다른 거래 포함
        assertThat(r.requestId()).isEqualTo("r1");
    }

    @Test
    void largeBucketsAreSplitByTargetsAndEveryChunkKeepsTheFullWindow() {
        List<Row> pool = new ArrayList<>();
        List<Row> targets = new ArrayList<>();
        for (int d = 1; d <= 9; d++) {
            Row r = row(String.format("2019-05-%02d", d), "cafe", false);
            pool.add(r);
            targets.add(r);
        }
        pool.add(row("2019-04-10", "cafe", true));
        ClassificationBatcher.Batches b = split(targets, pool, 4, 12);
        assertThat(b.requests()).hasSize(3);   // 4 + 4 + 1
        assertEquivalent(targets, pool, b.requests());
        for (ClassificationRequest r : b.requests()) {
            assertThat(r.targets().size() + r.history().size()).isEqualTo(10);   // 창 전체
        }
    }

    @Test
    void randomDataSplitsAreEquivalentAndDeterministicRegardlessOfInputOrder() {
        Random rnd = new Random(42);
        List<Row> pool = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            String desc = "m" + rnd.nextInt(25);
            String date = YearMonth.of(2019, 1).plusMonths(rnd.nextInt(14)).atDay(1 + rnd.nextInt(28)).toString();
            pool.add(row(date, desc, rnd.nextInt(10) == 0));
        }
        List<Row> targets = pool.stream().filter(r -> !r.userOverridden() && rnd.nextInt(3) > 0).toList();
        for (int[] lim : new int[][] {{1, 80}, {7, 80}, {50, 200}, {500, 2000}}) {
            ClassificationBatcher.Batches b = split(targets, pool, lim[0], lim[1]);
            assertEquivalent(targets, pool, b.requests());
            for (ClassificationRequest r : b.requests()) {
                assertThat(r.targets()).hasSizeLessThanOrEqualTo(lim[0]);
                assertThat(r.targets().size() + r.history().size()).isLessThanOrEqualTo(lim[1]);
            }
            List<Row> shuffled = new ArrayList<>(pool);
            Collections.shuffle(shuffled, new Random(7));
            List<Row> shuffledTargets = new ArrayList<>(targets);
            Collections.shuffle(shuffledTargets, new Random(9));
            assertThat(split(shuffledTargets, shuffled, lim[0], lim[1]).requests()).isEqualTo(b.requests());
        }
    }

    @Test
    void aWindowLargerThanThePoolLimitCannotBeSplitSafelyAndFails() {
        List<Row> pool = new ArrayList<>();
        for (int d = 1; d <= 6; d++) {
            pool.add(row(String.format("2019-05-%02d", d), "cafe", false));
        }
        assertThatThrownBy(() -> split(List.of(pool.getFirst()), pool, 5, 5))
                .isInstanceOf(ClassificationBatcher.TooLargeException.class);
        assertThat(split(List.of(), pool, 5, 5).requests()).isEmpty();
    }
}
