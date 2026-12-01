package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Key;
import com.soloproject.backend.analysis.anomaly.AnomalyInputReader.Interval;

/**
 * 이상 판정 날짜 규칙 (DB 없음, P5 K12). Python {@code app/domain/dates.py minus_months}와 같은 규칙이어야 한다.
 * 실제 Python 값과의 비교는 측정 테스트({@code AnomalyMeasurement})에서 한다.
 */
class AnomalyImpactUnitTest {

    private static LocalDate d(String s) {
        return LocalDate.parse(s);
    }

    @Test
    void minusTwelveMonthsClampsToTheMonthEndLikePython() {
        // Python docstring 예시와 P4 A5
        assertThat(AnomalyInputReader.minusMonths(d("2020-02-29"), 12)).isEqualTo(d("2019-02-28"));
        assertThat(AnomalyInputReader.minusMonths(d("2019-03-31"), 1)).isEqualTo(d("2019-02-28"));
        assertThat(AnomalyInputReader.windowStart(d("2019-01-15"))).isEqualTo(d("2018-01-15"));
        assertThat(AnomalyInputReader.windowStart(d("2021-02-28"))).isEqualTo(d("2020-02-28"));
        assertThat(AnomalyInputReader.windowStart(d("2024-02-29"))).isEqualTo(d("2023-02-28"));
    }

    @Test
    void impactEndExamples() {
        assertThat(AnomalyInputReader.impactEnd(d("2019-02-28"))).isEqualTo(d("2020-02-29"));   // 윤년 앞 월말
        assertThat(AnomalyInputReader.impactEnd(d("2020-02-29"))).isEqualTo(d("2021-02-28"));
        assertThat(AnomalyInputReader.impactEnd(d("2019-01-30"))).isEqualTo(d("2020-01-30"));
        assertThat(AnomalyInputReader.impactEnd(d("2020-02-28"))).isEqualTo(d("2021-02-28"));   // 윤년의 28일은 월말 아님
        assertThat(AnomalyInputReader.impactEnd(d("2019-12-31"))).isEqualTo(d("2020-12-31"));   // 연도 경계
        assertThat(AnomalyInputReader.impactEnd(d("2019-04-30"))).isEqualTo(d("2020-04-30"));
        // 단순 plusMonths(12)는 2019-02-28 → 2020-02-28이라 2020-02-29를 놓친다
        assertThat(d("2019-02-28").plusMonths(12)).isEqualTo(d("2020-02-28"));
    }

    /** 모든 (d, X) 쌍에서: X ∈ [d + 1, upper(d)] ⇔ d ∈ 대상 X의 기준 분포 [minus12(X), X − 1] */
    @Test
    void impactRangeIsExactlyTheSetOfTargetsWhoseWindowContainsTheChange() {
        int checked = 0;
        for (LocalDate day = d("2015-01-01"); day.isBefore(d("2029-01-01")); day = day.plusDays(1)) {
            LocalDate end = AnomalyInputReader.impactEnd(day);
            for (LocalDate x = day.minusDays(3); x.isBefore(day.plusDays(400)); x = x.plusDays(1)) {
                boolean inWindow = !day.isBefore(x.minusYears(1)) && day.isBefore(x);   // 독립 구현
                boolean inImpact = x.isAfter(day) && !x.isAfter(end);
                assertThat(inImpact).as("d=%s X=%s", day, x).isEqualTo(inWindow);
                checked++;
            }
        }
        assertThat(checked).isGreaterThan(2_000_000);
    }

    @Test
    void windowStartEqualsAnIndependentOneYearSubtractionForEveryDay() {
        for (LocalDate x = d("2000-01-01"); x.isBefore(d("2040-01-01")); x = x.plusDays(1)) {
            assertThat(AnomalyInputReader.windowStart(x)).as("%s", x).isEqualTo(x.minusYears(1));
        }
    }

    @Test
    void overlappingAndAdjacentIntervalsMergeButSeparatedOnesStaySeparate() {
        List<Interval> merged = AnomalyInputReader.merge(List.of(
                new Interval(d("2019-05-10"), d("2019-06-01")),
                new Interval(d("2019-01-01"), d("2019-02-01")),
                new Interval(d("2019-02-02"), d("2019-03-01")),    // 맞닿음
                new Interval(d("2019-05-01"), d("2019-05-20")),    // 겹침
                new Interval(d("2019-04-01"), d("2019-03-31"))));  // 빈 구간
        assertThat(merged).containsExactly(new Interval(d("2019-01-01"), d("2019-03-01")),
                new Interval(d("2019-05-01"), d("2019-06-01")));
    }

    @Test
    void impactIntervalsArePerCategoryAndStartTheDayAfterTheChange() {
        Map<String, List<Interval>> m = AnomalyInputReader.impactIntervals(List.of(
                new Key("Groceries", d("2017-03-05")), new Key("Groceries", d("2019-08-01")),
                new Key("Groceries", d("2019-08-02")), new Key("Shopping", d("2019-02-28"))));
        assertThat(m.get("Groceries")).containsExactly(new Interval(d("2017-03-06"), d("2018-03-05")),
                new Interval(d("2019-08-02"), d("2020-08-02")));   // 2년 떨어진 변경은 따로 (사이 기간은 재판정 안 함)
        assertThat(m.get("Shopping")).containsExactly(new Interval(d("2019-03-01"), d("2020-02-29")));
    }
}
