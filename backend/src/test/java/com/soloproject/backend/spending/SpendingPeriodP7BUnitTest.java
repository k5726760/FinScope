package com.soloproject.backend.spending;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;

/** P7-B S1 기간 해석·비중 표시값 (SPEC §3.G). 기대값은 손으로 계산한 달력 날짜·백분율이다 */
class SpendingPeriodP7BUnitTest {

    private static SpendingPeriod.Range r(SpendingPeriod p, String today) {
        return p.resolve(LocalDate.parse(today));
    }

    @Test
    void thisMonthRunsFromTheFirstDayToToday() {
        assertThat(r(SpendingPeriod.THIS_MONTH, "2026-12-18"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-18")));
        SpendingPeriod.Range first = r(SpendingPeriod.THIS_MONTH, "2026-12-01");   // 1일이면 하루
        assertThat(first.from()).isEqualTo(first.to()).isEqualTo(LocalDate.parse("2026-12-01"));
        assertThat(first.days()).isEqualTo(1);
    }

    @Test
    void lastMonthIsTheWholePreviousCalendarMonthIncludingFebruaryAndYearRollover() {
        assertThat(r(SpendingPeriod.LAST_MONTH, "2026-12-18"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-30")));
        assertThat(r(SpendingPeriod.LAST_MONTH, "2028-03-31"))   // 윤년 2월
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2028-02-01"), LocalDate.parse("2028-02-29")));
        assertThat(r(SpendingPeriod.LAST_MONTH, "2027-03-01"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2027-02-01"), LocalDate.parse("2027-02-28")));
        assertThat(r(SpendingPeriod.LAST_MONTH, "2027-01-15"))   // 연도 넘김
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-31")));
        assertThat(r(SpendingPeriod.LAST_MONTH, "2026-12-18").days()).isEqualTo(30);
    }

    @Test
    void lastThreeAndSixMonthsIncludeThisMonthAndStartOnTheFirstDay() {
        assertThat(r(SpendingPeriod.LAST_3_MONTHS, "2026-12-18"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-12-18")));
        assertThat(r(SpendingPeriod.LAST_6_MONTHS, "2026-12-18"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-07-01"), LocalDate.parse("2026-12-18")));
        assertThat(r(SpendingPeriod.LAST_3_MONTHS, "2027-01-31"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-11-01"), LocalDate.parse("2027-01-31")));
        assertThat(r(SpendingPeriod.LAST_6_MONTHS, "2027-02-28"))
                .isEqualTo(new SpendingPeriod.Range(LocalDate.parse("2026-09-01"), LocalDate.parse("2027-02-28")));
        assertThat(r(SpendingPeriod.LAST_3_MONTHS, "2026-12-18").days()).isEqualTo(31 + 30 + 18);
    }

    @Test
    void parseAcceptsOnlyTheFourExactValues() {
        assertThat(SpendingPeriod.parse("LAST_MONTH")).isEqualTo(SpendingPeriod.LAST_MONTH);
        for (String bad : new String[] {null, "", " ", "last_month", "LAST_12_MONTHS", "THIS_MONTH "}) {
            assertThatThrownBy(() -> SpendingPeriod.parse(bad)).as(String.valueOf(bad)).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void shareIsAPercentStringWithTwoDecimalsHalfUp() {
        assertThat(SpendingService.share(BigInteger.valueOf(1), BigInteger.valueOf(3))).isEqualTo("33.33");
        assertThat(SpendingService.share(BigInteger.valueOf(2), BigInteger.valueOf(3))).isEqualTo("66.67");
        assertThat(SpendingService.share(BigInteger.valueOf(1), BigInteger.valueOf(8))).isEqualTo("12.50");
        assertThat(SpendingService.share(BigInteger.valueOf(1), BigInteger.valueOf(80000))).isEqualTo("0.00");   // 0.00125
        assertThat(SpendingService.share(BigInteger.valueOf(1), BigInteger.valueOf(40000))).isEqualTo("0.00");   // 0.0025 → HALF_UP 0.00
        assertThat(SpendingService.share(BigInteger.valueOf(1), BigInteger.valueOf(400))).isEqualTo("0.25");
        assertThat(SpendingService.share(BigInteger.valueOf(5), BigInteger.valueOf(5))).isEqualTo("100.00");
        assertThat(SpendingService.share(BigInteger.ZERO, BigInteger.ZERO)).isEqualTo("0.00");
    }
}
