package com.soloproject.backend.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.profile.domain.PayCycle;

/** 단위 테스트: 정규화, fingerprint(AGENTS §9.1 수집 항목), 표준 카테고리, 환산 월급 */
class LedgerDomainUnitTest {

    private static final LocalDate DAY = LocalDate.of(2019, 9, 22);

    @Test
    void normalizesSpacesCaseAndSymbols() {
        assertThat(DescriptionNormalizer.normalize("  Mike's  Construction Co. ")).isEqualTo("mike s construction co");
        assertThat(DescriptionNormalizer.normalize("ＳＴＡＲＢＵＣＫＳ #123")).isEqualTo("starbucks 123");
        assertThat(DescriptionNormalizer.normalize("전통시장  현금!")).isEqualTo("전통시장 현금");
        assertThat(DescriptionNormalizer.normalize("***")).isEmpty();
        assertThat(DescriptionNormalizer.normalize(null)).isEmpty();
    }

    private static final java.time.Instant KEY_AT = java.time.Instant.parse("2026-11-24T06:31:00.123456789Z");

    @Test
    void manualFingerprintDependsOnKeyAndKeyCreationTime() {
        String a = RowFingerprintGenerator.manual(1, "key-1", KEY_AT);
        assertThat(a).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(RowFingerprintGenerator.manual(1, "key-1", KEY_AT)).isEqualTo(a);
        assertThat(RowFingerprintGenerator.manual(1, "key-2", KEY_AT)).isNotEqualTo(a); // 같은 날 같은 커피 두 번 → 2건
        assertThat(RowFingerprintGenerator.manual(2, "key-1", KEY_AT)).isNotEqualTo(a);
        // 만료 후 같은 키 재사용: 새 생성 시각 → 다른 fingerprint
        assertThat(RowFingerprintGenerator.manual(1, "key-1", KEY_AT.plusSeconds(86_400))).isNotEqualTo(a);
        // 마이크로초 아래(나노초)는 저장 정밀도에 맞춰 버린다
        assertThat(RowFingerprintGenerator.manual(1, "key-1", java.time.Instant.parse("2026-11-24T06:31:00.123456Z")))
                .isEqualTo(a);
        assertThat(RowFingerprintGenerator.manual(1, "key-1", java.time.Instant.parse("2026-11-24T06:31:00.123457Z")))
                .isNotEqualTo(a);
    }

    @Test
    void keyCreatedAtIsFormattedInUtcWithFixedMicroseconds() {
        assertThat(RowFingerprintGenerator.formatKeyCreatedAt(KEY_AT)).isEqualTo("2026-11-24T06:31:00.123456Z");
        assertThat(RowFingerprintGenerator.formatKeyCreatedAt(java.time.Instant.parse("2026-11-24T06:31:00Z")))
                .isEqualTo("2026-11-24T06:31:00.000000Z");
    }

    @Test
    void legacyManualFingerprintNeverCollidesWithNewFormula() {
        assertThat(RowFingerprintGenerator.legacyManual(1, "key-1"))
                .isNotEqualTo(RowFingerprintGenerator.manual(1, "key-1", KEY_AT))
                .isEqualTo(RowFingerprintGenerator.legacyManual(1, "key-1"));
    }

    @Test
    void sameDaySameAmountRowsDifferByOccurrenceIndex() {
        String key = RowFingerprintGenerator.krwAmountKey(4500);
        String first = RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "NORMAL", "starbucks", key, "Platinum Card", 0);
        String second = RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "NORMAL", "starbucks", key, "Platinum Card", 1);
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void paymentAndRefundOnSameDayDifferByEntryKind() {
        String key = RowFingerprintGenerator.krwAmountKey(30000);
        assertThat(RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "NORMAL", "shop", key, "Card", 0))
                .isNotEqualTo(RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "REFUND", "shop", key, "Card", 0));
    }

    @Test
    void sameUsdAmountGivesSameFingerprintRegardlessOfExchangeRate() {
        // 환율이 달라도 amount_key는 원통화·원금액이므로 같다 (SPEC §2.4)
        String k1 = RowFingerprintGenerator.foreignAmountKey("usd", new BigDecimal("11.1"));
        String k2 = RowFingerprintGenerator.foreignAmountKey("USD", new BigDecimal("11.10"));
        assertThat(k1).isEqualTo("USD:11.10").isEqualTo(k2);
        assertThat(RowFingerprintGenerator.foreignAmountKey("USD", new BigDecimal("1E+1"))).isEqualTo("USD:10.00");
        assertThat(RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "NORMAL", "x", k1, null, 0))
                .isEqualTo(RowFingerprintGenerator.csv(1, DAY, "EXPENSE", "NORMAL", "x", k2, "", 0));
    }

    @Test
    void biweeklyMonthlyIncomeIsFlooredAndMonthlyIsAsIs() {
        assertThat(PayCycle.BIWEEKLY.monthlyIncome(2_690_000)).isEqualTo(5_828_333); // 69,940,000 ÷ 12 = 5,828,333.33 → 버림 (API §3 예시)
        assertThat(PayCycle.BIWEEKLY.monthlyIncome(7)).isEqualTo(15);                 // 182 / 12 = 15.17 → 15
        assertThat(PayCycle.BIWEEKLY.monthlyIncome(0)).isZero();
        assertThat(PayCycle.MONTHLY.monthlyIncome(2_000_000)).isEqualTo(2_000_000);
    }

    @Test
    void standardCategoriesFollowSpecRules() {
        assertThat(StandardCategories.all()).hasSize(22);
        assertThat(StandardCategories.all()).filteredOn(StandardCategories.Category::fixedByRule)
                .extracting(StandardCategories.Category::code)
                .containsExactlyInAnyOrder("Mortgage & Rent", "Utilities", "Mobile Phone", "Internet",
                        "Auto Insurance", "Television");
        assertThat(StandardCategories.all()).filteredOn(StandardCategories.Category::recurrenceExcluded).hasSize(11);
        assertThat(StandardCategories.contains("Groceries")).isTrue();
        assertThat(StandardCategories.contains("groceries")).isFalse();
        assertThat(StandardCategories.isCardPayment("Credit Card Payment")).isTrue();
    }
}
