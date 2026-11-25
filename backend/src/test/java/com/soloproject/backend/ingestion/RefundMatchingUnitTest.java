package com.soloproject.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.ingestion.RefundMatching.Candidate;
import com.soloproject.backend.ingestion.RefundMatching.Decision;
import com.soloproject.backend.ingestion.RefundMatching.Money;
import com.soloproject.backend.ingestion.RefundMatching.UnmatchedReason;

/** 환불 매칭 규칙 단위 테스트 (SPEC §2.2 규칙 5, AGENTS §9.1 환불 매칭, D5) */
class RefundMatchingUnitTest {

    private static final LocalDate REFUND_DAY = LocalDate.of(2026, 11, 20);
    private static final Money KRW_10000 = new Money(10000, null, null);

    private static Candidate c(long id, LocalDate date, long amount, boolean refunded) {
        return new Candidate(id, date, new Money(amount, null, null), refunded);
    }

    @Test
    void fullRefundMatchesSameAmount() {
        Decision d = RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(c(5, REFUND_DAY.minusDays(3), 10000, false)));
        assertThat(d.matchedId()).contains(5L);
    }

    @Test
    void multipleCandidatesPickMostRecentThenSmallestId() {
        Decision d = RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(
                c(1, REFUND_DAY.minusDays(10), 10000, false),
                c(9, REFUND_DAY.minusDays(2), 10000, false),
                c(7, REFUND_DAY.minusDays(2), 10000, false)));
        assertThat(d.matchedId()).contains(7L);
    }

    @Test
    void windowIncludesRefundDayAndExactly90DaysBefore() {
        assertThat(RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(c(1, REFUND_DAY, 10000, false))).matchedId())
                .contains(1L);
        assertThat(RefundMatching.decide(REFUND_DAY, KRW_10000,
                List.of(c(2, REFUND_DAY.minusDays(90), 10000, false))).matchedId()).contains(2L);
        Decision tooOld = RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(c(3, REFUND_DAY.minusDays(91), 10000, false)));
        assertThat(tooOld.reason()).isEqualTo(UnmatchedReason.ORIGINAL_NOT_FOUND);
        Decision after = RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(c(4, REFUND_DAY.plusDays(1), 10000, false)));
        assertThat(after.reason()).isEqualTo(UnmatchedReason.ORIGINAL_NOT_FOUND);
    }

    @Test
    void reasonPrecedenceAlreadyRefundedThenAmountMismatchThenNotFound() {
        assertThat(RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(
                c(1, REFUND_DAY.minusDays(1), 10000, true), c(2, REFUND_DAY.minusDays(1), 3000, false))).reason())
                .isEqualTo(UnmatchedReason.ALREADY_REFUNDED);
        assertThat(RefundMatching.decide(REFUND_DAY, KRW_10000, List.of(c(2, REFUND_DAY.minusDays(1), 30000, false)))
                .reason()).isEqualTo(UnmatchedReason.AMOUNT_MISMATCH);
        assertThat(RefundMatching.decide(REFUND_DAY, KRW_10000, List.of()).reason())
                .isEqualTo(UnmatchedReason.ORIGINAL_NOT_FOUND);
    }

    @Test
    void foreignAmountsCompareOriginalCurrencyAndAmount() {
        Money usd = new Money(14943, "USD", new BigDecimal("11.11"));
        Candidate sameUsdOtherRate = new Candidate(1, REFUND_DAY, new Money(14443, "USD", new BigDecimal("11.110")), false);
        assertThat(RefundMatching.decide(REFUND_DAY, usd, List.of(sameUsdOtherRate)).matchedId()).contains(1L);
        Candidate krwSameWon = new Candidate(2, REFUND_DAY, new Money(14943, null, null), false);
        assertThat(RefundMatching.decide(REFUND_DAY, usd, List.of(krwSameWon)).reason())
                .isEqualTo(UnmatchedReason.AMOUNT_MISMATCH);
    }
}
