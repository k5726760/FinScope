package com.soloproject.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

/** 정규화·환율·fingerprint·실패율 단위 테스트 (Spring 없음). AGENTS §9.1 반올림·수집, SPEC §2.4, D5 */
class IngestionNormalizerUnitTest {

    private static final String K_HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name\n";
    private static final String C_HEADER = "이용일자,카드명,가맹점명,이용금액,업종,취소여부\n";
    private static final BigDecimal RATE = new BigDecimal("1345");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private static NormalizedImport kaggle(long userId, BigDecimal rate, String... rows) {
        ParseResult p = new KaggleSampleCsvAdapter().parse((K_HEADER + String.join("\n", rows) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        return IngestionNormalizer.normalize(userId, p, rate, TODAY);
    }

    private static NormalizedImport card(long userId, String... rows) {
        ParseResult p = new DomesticCardCsvAdapter().parse((C_HEADER + String.join("\n", rows) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        return IngestionNormalizer.normalize(userId, p, null, TODAY);
    }

    private static List<String> fingerprints(NormalizedImport n) {
        return n.rows().stream().map(NormalizedRow::rowFingerprint).toList();
    }

    @Test
    void currencyConversionUsesHalfUpAndKeepsOriginalAmount() {
        NormalizedImport n = kaggle(1, RATE, "1/1/2018,A,11.11,debit,Shopping,X", "1/1/2018,B,0.37,debit,Shopping,X");
        // 11.11 × 1345 = 14942.95 → 14943 (HALF_UP), 0.37 × 1345 = 497.65 → 498
        assertThat(n.rows().get(0).amountKrw()).isEqualTo(14943);
        assertThat(n.rows().get(0).originalAmount()).isEqualByComparingTo("11.11");
        assertThat(n.rows().get(0).originalCurrency()).isEqualTo("USD");
        assertThat(n.rows().get(1).amountKrw()).isEqualTo(498);
        NormalizedImport half = kaggle(1, new BigDecimal("0.5"), "1/1/2018,A,1,debit,Shopping,X");
        assertThat(half.rows().getFirst().amountKrw()).isEqualTo(1);   // 0.5 → 1
    }

    @Test
    void sameUsdTransactionWithDifferentRatesHasSameFingerprint() {
        NormalizedImport a = kaggle(1, RATE, "1/1/2018,A,11.11,debit,Shopping,X");
        NormalizedImport b = kaggle(1, new BigDecimal("1300.5"), "1/1/2018,A,11.11,debit,Shopping,X");
        assertThat(a.rows().getFirst().amountKrw()).isNotEqualTo(b.rows().getFirst().amountKrw());
        assertThat(fingerprints(a)).isEqualTo(fingerprints(b));
    }

    @Test
    void twoIdenticalRowsSameDayAreBothKeptWithDifferentOccurrence() {
        NormalizedImport n = kaggle(1, RATE, "1/1/2018,Coffee,5,debit,Coffee Shops,X",
                "1/1/2018,Coffee,5,debit,Coffee Shops,X");
        assertThat(n.rows()).hasSize(2);
        assertThat(fingerprints(n)).doesNotHaveDuplicates();
    }

    @Test
    void paymentAndRefundSameDaySameAmountHaveDifferentFingerprints() {
        NormalizedImport n = card(1, "2026-11-01,카드A,가게,10000,일반음식점,N", "2026-11-01,카드A,가게,-10000,일반음식점,Y");
        assertThat(n.rows()).hasSize(2);
        assertThat(fingerprints(n)).doesNotHaveDuplicates();
        NormalizedRow refund = n.rows().get(1);
        assertThat(refund.entryKind()).isEqualTo("REFUND");
        assertThat(refund.txType()).isEqualTo("EXPENSE");
        assertThat(refund.excluded()).isTrue();
        assertThat(refund.exclusionReason()).isEqualTo("REFUND_UNMATCHED");
        assertThat(refund.expenseType()).isNull();
        assertThat(refund.amountKrw()).isEqualTo(10000);
    }

    @Test
    void reorderedRowsGiveSameFingerprintSetAndUsersAreIsolated() {
        String[] rows = {"1/1/2018,Coffee,5,debit,Coffee Shops,X", "1/2/2018,Gas,40,debit,Gas & Fuel,X",
                "1/1/2018,Coffee,5,debit,Coffee Shops,X"};
        NormalizedImport original = kaggle(1, RATE, rows);
        NormalizedImport reordered = kaggle(1, RATE, rows[1], rows[2], rows[0]);
        assertThat(fingerprints(reordered)).containsExactlyInAnyOrderElementsOf(fingerprints(original));
        assertThat(fingerprints(kaggle(2, RATE, rows))).doesNotContainAnyElementsOf(fingerprints(original));
    }

    @Test
    void cardPaymentIsExcludedIncomeHasNoExpenseType() {
        NormalizedImport n = kaggle(1, RATE, "1/3/2018,Credit Card Payment,754.09,debit,Credit Card Payment,Checking",
                "1/3/2018,Credit Card Payment,754.09,credit,Credit Card Payment,Platinum Card",
                "1/12/2018,Paycheck,2000,credit,Paycheck,Checking", "1/12/2018,Food,10,debit,Groceries,Checking");
        assertThat(n.rows()).extracting(NormalizedRow::exclusionReason)
                .containsExactly("CARD_PAYMENT", "CARD_PAYMENT", null, null);
        assertThat(n.rows()).extracting(NormalizedRow::expenseType).containsExactly(null, null, null, "UNCLASSIFIED");
    }

    @Test
    void futureDateRowsFailAndDoNotExtendPeriodTodayIsAllowed() {
        NormalizedImport n = kaggle(1, RATE, "11/24/2026,A,1,debit,Shopping,X", "11/25/2026,B,1,debit,Shopping,X",
                "11/26/2026,C,1,debit,Shopping,X");
        assertThat(n.rows()).hasSize(2);
        assertThat(n.failures()).containsExactly(new RowFailure(3, "FUTURE_DATE"));
        assertThat(n.periodStart()).isEqualTo(LocalDate.of(2026, 11, 24));
        assertThat(n.periodEnd()).isEqualTo(TODAY);
    }

    @Test
    void convertedAmountMustBeInRange() {
        NormalizedImport n = kaggle(1, RATE, "1/1/2018,Huge,800000000,debit,Shopping,X", "1/1/2018,Tiny,0.01,debit,Shopping,X");
        assertThat(n.failures()).containsExactly(new RowFailure(1, "AMOUNT_OUT_OF_RANGE"));
        assertThat(n.rows().getFirst().amountKrw()).isEqualTo(13);  // 0.01 × 1345 = 13.45 → 13
        NormalizedImport zero = kaggle(1, new BigDecimal("0.0001"), "1/1/2018,Tiny,0.01,debit,Shopping,X");
        assertThat(zero.failures()).containsExactly(new RowFailure(1, "AMOUNT_OUT_OF_RANGE"));
    }

    @Test
    void failureThresholdIsStrictlyMoreThanHalf() {
        NormalizedImport half = kaggle(1, RATE, "1/1/2018,A,1,debit,Shopping,X", "bad,B,1,debit,Shopping,X");
        assertThat(half.failedCount()).isEqualTo(1);
        assertThat(half.totalRows()).isEqualTo(2);
        assertThat(half.exceedsFailureThreshold()).isFalse();

        NormalizedImport over = kaggle(1, RATE, "1/1/2018,A,1,debit,Shopping,X", "bad,B,1,debit,Shopping,X",
                "bad,C,1,debit,Shopping,X");
        assertThat(over.exceedsFailureThreshold()).isTrue();
    }

    @Test
    void failuresAreSortedByRowAcrossAdapterAndNormalizer() {
        NormalizedImport n = kaggle(1, RATE, "12/31/2026,Future,1,debit,Shopping,X", "bad,B,1,debit,Shopping,X");
        assertThat(n.failures()).containsExactly(new RowFailure(1, "FUTURE_DATE"), new RowFailure(2, "INVALID_DATE"));
    }
}
