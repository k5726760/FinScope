package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.money.MoneyRounding;

/**
 * P7-B S4 기준값 재계산 (SPEC §3.G). 점수 기대값(4.789, 632.139)은 Analytics {@code app.domain.anomaly._z_string}에 같은 표본을
 * 넣어 따로 얻은 값이고, 평균·증가액은 손 계산이다(계산기 출력을 기대값으로 쓰지 않음).
 */
class AnomalyBaselineP7BUnitTest {

    private static AnomalyBaseline.Sums sums(List<Long> samples) {
        BigInteger s = BigInteger.ZERO;
        BigInteger q = BigInteger.ZERO;
        for (long a : samples) {
            s = s.add(BigInteger.valueOf(a));
            q = q.add(BigInteger.valueOf(a).pow(2));
        }
        return new AnomalyBaseline.Sums(samples.size(), s, q);
    }

    private static AnomalyBaseline.Target target(long amount, String score) {
        return new AnomalyBaseline.Target(1, LocalDate.parse("2026-11-20"), "Shopping", amount, "Z_SCORE",
                score == null ? null : new BigDecimal(score));
    }

    private static final List<Long> ONE_TO_TEN = IntStream.rangeClosed(1, 10).mapToObj(i -> i * 1000L).toList();

    @Test
    void matchingScoreGivesExactAverageAndExcess() {
        AnomalyBaseline.Result r = AnomalyBaseline.evaluate(target(20_000, "4.789"), sums(ONE_TO_TEN));
        assertThat(r.status()).isEqualTo(AnomalyBaseline.Status.AVAILABLE);
        assertThat(r.average().toPlainString()).isEqualTo("5500.00");
        assertThat(r.excess()).isEqualTo(14_500L);
        assertThat(r.size()).isEqualTo(10);
    }

    @Test
    void excessIsTruncatedTowardZeroNotRounded() {
        // 표본 1,000 … 9,000 + 10,001: 평균 5,500.1, 증가액 14,499.9 → 버림 14,499 (HALF_UP이면 14,500)
        List<Long> s = new java.util.ArrayList<>(IntStream.rangeClosed(1, 9).mapToObj(i -> i * 1000L).toList());
        s.add(10_001L);
        AnomalyBaseline.Result r = AnomalyBaseline.evaluate(target(20_000, "4.789"), sums(s));
        assertThat(r.status()).isEqualTo(AnomalyBaseline.Status.AVAILABLE);
        assertThat(r.average().toPlainString()).isEqualTo("5500.10");
        assertThat(r.excess()).isEqualTo(14_499L);
        assertThat(MoneyRounding.ANOMALY_EXCESS_DISPLAY).isEqualTo(java.math.RoundingMode.DOWN);
    }

    @Test
    void largeScoreReproducesTheAnalyticsString() {
        List<Long> s = new java.util.ArrayList<>(java.util.Collections.nCopies(9, 10_000L));
        s.add(10_100L);   // 평균 10,010, 분산 1,000
        AnomalyBaseline.Result r = AnomalyBaseline.evaluate(target(30_000, "632.139"), sums(s));
        assertThat(r.status()).isEqualTo(AnomalyBaseline.Status.AVAILABLE);
        assertThat(r.average().toPlainString()).isEqualTo("10010.00");
        assertThat(r.excess()).isEqualTo(19_990L);
    }

    @Test
    void differentStoredScoreMeansTheBaselineChanged() {
        assertThat(AnomalyBaseline.evaluate(target(20_000, "4.790"), sums(ONE_TO_TEN)).status())
                .isEqualTo(AnomalyBaseline.Status.BASELINE_CHANGED);
        assertThat(AnomalyBaseline.evaluate(target(20_000, "4.788"), sums(ONE_TO_TEN)).status())
                .isEqualTo(AnomalyBaseline.Status.BASELINE_CHANGED);
        // 지금 표본으로는 더 이상 이상 지출이 아님 (z = 2.477 < 2.5): 저장 점수가 그 값이어도 기준값을 주지 않는다
        assertThat(AnomalyBaseline.evaluate(target(13_000, "2.477"), sums(ONE_TO_TEN)).status())
                .isEqualTo(AnomalyBaseline.Status.BASELINE_CHANGED);
        // 점수·사유가 없는 행
        assertThat(AnomalyBaseline.evaluate(target(20_000, null), sums(ONE_TO_TEN)).status())
                .isEqualTo(AnomalyBaseline.Status.BASELINE_CHANGED);
        AnomalyBaseline.Target otherReason = new AnomalyBaseline.Target(1, LocalDate.parse("2026-11-20"), "Shopping",
                20_000, "ZERO_VARIANCE", new BigDecimal("4.789"));
        assertThat(AnomalyBaseline.evaluate(otherReason, sums(ONE_TO_TEN)).status())
                .isEqualTo(AnomalyBaseline.Status.BASELINE_CHANGED);
    }

    @Test
    void fewerThanTenSamplesOrZeroVarianceIsInsufficientAndHasNoValues() {
        AnomalyBaseline.Result nine = AnomalyBaseline.evaluate(target(20_000, "4.789"), sums(ONE_TO_TEN.subList(0, 9)));
        assertThat(nine.status()).isEqualTo(AnomalyBaseline.Status.INSUFFICIENT_BASELINE);
        assertThat(nine.average()).isNull();
        assertThat(nine.excess()).isNull();
        assertThat(nine.size()).isNull();
        AnomalyBaseline.Result flat = AnomalyBaseline.evaluate(target(20_000, "4.789"),
                sums(java.util.Collections.nCopies(12, 5_000L)));
        assertThat(flat.status()).isEqualTo(AnomalyBaseline.Status.INSUFFICIENT_BASELINE);
        assertThat(AnomalyBaseline.evaluate(target(20_000, "4.789"), new AnomalyBaseline.Sums(0, BigInteger.ZERO,
                BigInteger.ZERO)).status()).isEqualTo(AnomalyBaseline.Status.INSUFFICIENT_BASELINE);
    }

    @Test
    void scoreUsesSampleStandardDeviation() {
        // n − 1: 분산 9,166,666.67 → z 4.789. 모분산(n)이라면 z = 14500/2872.28 = 5.048
        BigDecimal z = AnomalyBaseline.score(BigInteger.valueOf(145_000), BigInteger.TEN,
                BigInteger.valueOf(825_000_000L), BigInteger.valueOf(90));
        assertThat(z.toPlainString()).isEqualTo("4.789");
    }
}
