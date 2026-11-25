package com.soloproject.backend.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** CSV 어댑터·파싱 단위 테스트 (Spring 없음, 가짜 fixture만). AGENTS §9.1 수집, D2·D3·D5 */
class CsvAdaptersUnitTest {

    private static final String K_HEADER = "Date,Description,Amount,Transaction Type,Category,Account Name\n";
    private static final String C_HEADER = "이용일자,카드명,가맹점명,이용금액,업종,취소여부\n";

    private final KaggleSampleCsvAdapter kaggle = new KaggleSampleCsvAdapter();
    private final DomesticCardCsvAdapter card = new DomesticCardCsvAdapter();

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> reasons(ParseResult r) {
        return r.failures().stream().map(f -> f.row() + ":" + f.reason()).toList();
    }

    @Nested
    class Kaggle {

        @Test
        void mapsDebitCreditAndKeepsUsdAmount() {
            ParseResult r = kaggle.parse(utf8(K_HEADER
                    + "1/1/2018,Amazon,11.11,debit,Shopping,Platinum Card\n"
                    + "01/12/2018,Biweekly Paycheck,2000,credit,Paycheck,Checking\n"
                    + "1/3/2018,Credit Card Payment,754.09,debit,Credit Card Payment,Checking\n"));
            assertThat(r.totalRows()).isEqualTo(3);
            assertThat(r.failures()).isEmpty();
            RawTransaction a = r.rows().getFirst();
            assertThat(a.rowNumber()).isEqualTo(1);
            assertThat(a.transactedOn()).isEqualTo(LocalDate.of(2018, 1, 1));
            assertThat(a.txType()).isEqualTo("EXPENSE");
            assertThat(a.amount()).isEqualByComparingTo("11.11");
            assertThat(a.currency()).isEqualTo("USD");
            assertThat(a.refund()).isFalse();
            assertThat(r.rows().get(1).txType()).isEqualTo("INCOME");
            assertThat(r.rows().get(1).transactedOn()).isEqualTo(LocalDate.of(2018, 1, 12));
        }

        @Test
        void quotedCommaAndNewlineAndRowNumbersCountRecordsNotLines() {
            ParseResult r = kaggle.parse(utf8(K_HEADER
                    + "1/1/2018,\"Mike's Construction, Co.\",8000,debit,Home Improvement,Checking\n"
                    + "\n"                                                       // 빈 줄은 레코드가 아니다
                    + "1/2/2018,\"Line1\nLine2\",5,debit,Shopping,\n"            // 따옴표 안 줄바꿈 = 한 레코드
                    + "13/1/2018,Bad,1,debit,Shopping,\n"));
            assertThat(r.totalRows()).isEqualTo(3);
            assertThat(r.rows().get(0).description()).isEqualTo("Mike's Construction, Co.");
            assertThat(r.rows().get(1).description()).isEqualTo("Line1\nLine2");
            assertThat(r.rows().get(1).rowNumber()).isEqualTo(2);
            assertThat(r.rows().get(1).accountName()).isNull();
            assertThat(reasons(r)).containsExactly("3:INVALID_DATE");
        }

        @Test
        void explicitRowFailureReasons() {
            ParseResult r = kaggle.parse(utf8(K_HEADER
                    + "1/1/2018,A,1,debit,Shopping\n"                       // 1 열 수
                    + "1/1/2018,,1,debit,Shopping,X\n"                      // 2 필수 누락
                    + "2/30/2018,A,1,debit,Shopping,X\n"                    // 3 없는 날짜
                    + "1/1/2018,A,-1,debit,Shopping,X\n"                    // 4 음수
                    + "1/1/2018,A,1.234,debit,Shopping,X\n"                 // 5 소수 셋째 자리
                    + "1/1/2018,A,1e3,debit,Shopping,X\n"                   // 6 지수 표기
                    + "1/1/2018,A,0,debit,Shopping,X\n"                     // 7 0원
                    + "1/1/2018,A,1,refund,Shopping,X\n"                    // 8 거래 종류
                    + "1/1/2018,A,1,debit,Pets,X\n"                         // 9 표준 카테고리 아님
                    + "1/1/2018," + "d".repeat(201) + ",1,debit,Shopping,X\n" // 10 설명 길이
                    + "1/1/2018,A,1,debit,Shopping," + "a".repeat(51) + "\n" // 11 계좌명 길이
                    + "1/1/2018,A,12345678901234,debit,Shopping,X\n"));     // 12 NUMERIC(15,2) 정수부 초과
            assertThat(reasons(r)).containsExactly("1:COLUMN_COUNT_MISMATCH", "2:MISSING_FIELD", "3:INVALID_DATE",
                    "4:INVALID_AMOUNT", "5:INVALID_AMOUNT", "6:INVALID_AMOUNT", "7:INVALID_AMOUNT",
                    "8:UNKNOWN_TRANSACTION_TYPE", "9:UNKNOWN_CATEGORY", "10:DESCRIPTION_TOO_LONG",
                    "11:ACCOUNT_NAME_TOO_LONG", "12:AMOUNT_OUT_OF_RANGE");
            assertThat(r.rows()).isEmpty();
        }

        @Test
        void headerMismatchMissingOrMalformedCsvIsFileFormatError() {
            assertThatThrownBy(() -> kaggle.parse(utf8("Date,Desc,Amount\n1/1/2018,A,1\n")))
                    .isInstanceOf(InvalidFileFormatException.class).hasMessage("HEADER_MISMATCH");
            assertThatThrownBy(() -> kaggle.parse(utf8("")))
                    .isInstanceOf(InvalidFileFormatException.class).hasMessage("HEADER_MISSING");
            assertThatThrownBy(() -> kaggle.parse(utf8(K_HEADER + "1/1/2018,\"unclosed,1,debit,Shopping,X\n")))
                    .isInstanceOf(InvalidFileFormatException.class).hasMessage("MALFORMED_CSV");
            assertThatThrownBy(() -> card.parse(utf8(K_HEADER)))
                    .isInstanceOf(InvalidFileFormatException.class).hasMessage("HEADER_MISMATCH");
        }

        @Test
        void headerOnlyFileHasNoRows() {
            ParseResult r = kaggle.parse(utf8(K_HEADER));
            assertThat(r.totalRows()).isZero();
        }
    }

    @Nested
    class DomesticCard {

        @Test
        void utf8BomAndCp949AreDecodedTheSame() {
            String text = C_HEADER + "2026-11-01,신한카드,스타벅스 강남점,\"4,500\",커피전문점,N\n";
            byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            byte[] utf8 = utf8(text);
            byte[] withBom = new byte[bom.length + utf8.length];
            System.arraycopy(bom, 0, withBom, 0, bom.length);
            System.arraycopy(utf8, 0, withBom, bom.length, utf8.length);
            byte[] cp949 = text.getBytes(CsvText.CP949);

            for (byte[] content : List.of(utf8, withBom, cp949)) {
                ParseResult r = card.parse(content);
                assertThat(r.failures()).isEmpty();
                RawTransaction t = r.rows().getFirst();
                assertThat(t.description()).isEqualTo("스타벅스 강남점");
                assertThat(t.amount()).isEqualByComparingTo("4500");
                assertThat(t.category()).isEqualTo("Coffee Shops");
                assertThat(t.accountName()).isEqualTo("신한카드");
                assertThat(t.currency()).isEqualTo("KRW");
                assertThat(t.txType()).isEqualTo("EXPENSE");
            }
        }

        @Test
        void undecodableBytesAreFileFormatError() {
            byte[] bad = new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xFD, (byte) 0x80, (byte) 0x81};
            assertThatThrownBy(() -> card.parse(bad)).isInstanceOf(InvalidFileFormatException.class)
                    .hasMessage("INVALID_ENCODING");
        }

        @Test
        void cancelFlagAndSignRules() {
            ParseResult r = card.parse(utf8(C_HEADER
                    + "2026-11-01,카드A,가게,10000,일반음식점,N\n"     // 1 일반
                    + "2026-11-02,카드A,가게,-10000,일반음식점,Y\n"    // 2 취소 (음수)
                    + "2026-11-02,카드A,가게,10000,일반음식점,y\n"     // 3 취소 (양수 + 표시, 대소문자 무시)
                    + "2026-11-03,카드A,가게,-10000,일반음식점,N\n"    // 4 충돌
                    + "2026-11-03,카드A,가게,10000,일반음식점,X\n"     // 5 잘못된 표시
                    + "2026-11-03,카드A,가게,0,일반음식점,N\n"))       // 6 0원
                    ;
            assertThat(r.rows()).hasSize(3);
            assertThat(r.rows().get(0).refund()).isFalse();
            assertThat(r.rows().get(1).refund()).isTrue();
            assertThat(r.rows().get(1).amount()).isEqualByComparingTo("10000");
            assertThat(r.rows().get(2).refund()).isTrue();
            assertThat(reasons(r)).containsExactly("4:CANCEL_FLAG_CONFLICT", "5:INVALID_CANCEL_FLAG", "6:INVALID_AMOUNT");
        }

        @Test
        void amountDatesAndCategoryMapping() {
            ParseResult r = card.parse(utf8(C_HEADER
                    + "2026.11.01,카드A,가게,\"1,234,567\",대형마트,N\n"   // 1 점 날짜, 쉼표 금액
                    + "2026-11-01,카드A,가게,\"12,34\",대형마트,N\n"       // 2 잘못된 쉼표
                    + "2026-11-01,카드A,가게,10.5,대형마트,N\n"            // 3 소수
                    + "2026-11-01,카드A,가게,1000000000000,대형마트,N\n"   // 4 1조 원 초과
                    + "2026-11-01,카드A,가게,1000,반려동물,N\n"            // 5 매핑표에 없는 업종
                    + "20261101,카드A,가게,1000,대형마트,N\n"              // 6 지원하지 않는 날짜 형식
                    + "2026-11-01,,가게,1000,대형마트,N\n"));              // 7 카드명 누락
            assertThat(r.rows()).hasSize(1);
            assertThat(r.rows().getFirst().amount()).isEqualByComparingTo(new BigDecimal("1234567"));
            assertThat(r.rows().getFirst().category()).isEqualTo("Groceries");
            assertThat(reasons(r)).containsExactly("2:INVALID_AMOUNT", "3:INVALID_AMOUNT", "4:AMOUNT_OUT_OF_RANGE",
                    "5:UNKNOWN_CATEGORY", "6:INVALID_DATE", "7:MISSING_FIELD");
        }

        @Test
        void mappingTableOnlyContainsStandardCategories() {
            assertThat(DomesticCategoryMapping.entries()).isNotEmpty();
            assertThat(DomesticCategoryMapping.toStandard("모르는업종")).isEmpty();
            assertThat(DomesticCategoryMapping.VERSION).isEqualTo("v1");
        }
    }
}
