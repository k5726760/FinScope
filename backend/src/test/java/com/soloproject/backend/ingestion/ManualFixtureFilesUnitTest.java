package com.soloproject.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 수동 검증 안내서(docs/manual-test/p3/README.md)의 가짜 fixture가 안내서에 적은 결과를 내는지 확인한다.
 * 실제 어댑터·정규화 로직으로 읽는다(Spring·DB 없음). 안내서와 fixture가 코드와 어긋나지 않게 하는 용도다.
 */
class ManualFixtureFilesUnitTest {

    private static final Path DIR = Path.of("..", "docs", "manual-test", "p3");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);
    private static final BigDecimal RATE = new BigDecimal("1345");

    private static byte[] read(String name) throws IOException {
        return Files.readAllBytes(DIR.resolve(name));
    }

    private static NormalizedImport kaggle(String name) throws IOException {
        return IngestionNormalizer.normalize(1, new KaggleSampleCsvAdapter().parse(read(name)), RATE, TODAY);
    }

    private static NormalizedImport card(String name) throws IOException {
        return IngestionNormalizer.normalize(1, new DomesticCardCsvAdapter().parse(read(name)), null, TODAY);
    }

    private static List<String> failures(NormalizedImport n) {
        return n.failures().stream().map(f -> f.row() + ":" + f.reason()).toList();
    }

    @Test
    void kaggleFixtures() throws IOException {
        NormalizedImport basic = kaggle("01_kaggle_basic.csv");
        assertThat(basic.rows()).hasSize(7);
        assertThat(basic.rows()).extracting(NormalizedRow::amountKrw)
                .containsExactly(14943L, 10760000L, 1014251L, 1014251L, 6053L, 6053L, 2690000L);
        assertThat(basic.rows()).extracting(NormalizedRow::exclusionReason)
                .containsExactly(null, null, "CARD_PAYMENT", "CARD_PAYMENT", null, null, null);
        assertThat(basic.periodStart()).isEqualTo(LocalDate.of(2018, 1, 1));
        assertThat(basic.periodEnd()).isEqualTo(LocalDate.of(2018, 1, 12));

        NormalizedImport reordered = kaggle("02_kaggle_reordered.csv");
        assertThat(reordered.rows()).extracting(NormalizedRow::rowFingerprint)
                .containsExactlyInAnyOrderElementsOf(basic.rows().stream().map(NormalizedRow::rowFingerprint).toList());
        assertThat(read("02_kaggle_reordered.csv")).isNotEqualTo(read("01_kaggle_basic.csv"));

        assertThat(kaggle("03_kaggle_overlap.csv").rows()).hasSize(3);
        NormalizedImport amazon1300 = IngestionNormalizer.normalize(1,
                new KaggleSampleCsvAdapter().parse(read("04_kaggle_amazon_only.csv")), new BigDecimal("1300"), TODAY);
        assertThat(amazon1300.rows().getFirst().rowFingerprint()).isEqualTo(basic.rows().getFirst().rowFingerprint());
        assertThat(amazon1300.rows().getFirst().amountKrw()).isEqualTo(14443L);
    }

    @Test
    void cardFixtures() throws IOException {
        NormalizedImport refunds = card("05_card_refunds_utf8.csv");
        assertThat(refunds.rows()).extracting(NormalizedRow::entryKind)
                .containsExactly("NORMAL", "REFUND", "NORMAL", "NORMAL", "REFUND", "REFUND");
        assertThat(refunds.failures()).isEmpty();

        NormalizedImport cp949 = card("06_card_late_original_cp949.csv");
        assertThat(cp949.rows()).extracting(NormalizedRow::description).containsExactly("온라인몰", "동네마트");
        assertThat(cp949.rows().getFirst().amountKrw()).isEqualTo(12000L);
        String asUtf8 = new String(read("06_card_late_original_cp949.csv"), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(asUtf8).doesNotContain("온라인몰");                       // 실제로 CP949로 저장된 파일이다

        NormalizedImport over = card("07_card_fail_rate_over_half.csv");
        assertThat(over.exceedsFailureThreshold()).isTrue();
        assertThat(failures(over)).containsExactly("2:INVALID_DATE", "3:UNKNOWN_CATEGORY");

        NormalizedImport half = card("08_card_half_failed.csv");
        assertThat(half.exceedsFailureThreshold()).isFalse();
        assertThat(failures(half)).containsExactly("2:CANCEL_FLAG_CONFLICT");

        NormalizedImport future = card("09_card_future_date.csv");
        assertThat(failures(future)).containsExactly("2:FUTURE_DATE");
        assertThat(future.periodEnd()).isEqualTo(LocalDate.of(2026, 11, 8));

        assertThat(card("10_card_header_only.csv").totalRows()).isZero();
        assertThatThrownBy(() -> new DomesticCardCsvAdapter().parse(read("01_kaggle_basic.csv")))
                .isInstanceOf(InvalidFileFormatException.class);
    }
}
