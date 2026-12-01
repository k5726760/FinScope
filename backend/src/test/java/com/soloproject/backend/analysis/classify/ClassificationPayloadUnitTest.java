package com.soloproject.backend.analysis.classify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.YearMonth;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** CLASSIFY 페이로드 해석 (DB 없음): 새 형식, P2·P3 레거시, 손상된 페이로드 구분 */
class ClassificationPayloadUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ClassificationInputReader READER = new ClassificationInputReader(null);

    private static ClassificationInputReader.Parsed parse(String json) {
        return READER.parse(JSON.readTree(json));
    }

    @Test
    void newManualPayloadKeepsBeforeAndAfterKeys() {
        ClassificationInputReader.Parsed p = parse("""
                {"trigger":"MANUAL_UPDATED","transaction_ids":[5],"affected":[{"category":"Shopping","date":"2019-09-05"}],
                 "classification_affected":[{"normalized_description":"gym a","date":"2019-09-05"},
                                            {"normalized_description":"gym b","date":"2019-12-05"}],
                 "_relay":{"reschedule_count":1}}""");
        assertThat(p.source().legacy()).isFalse();
        assertThat(p.classificationKeys()).containsExactly(
                new ClassificationInputReader.Key("gym a", YearMonth.of(2019, 9)),
                new ClassificationInputReader.Key("gym b", YearMonth.of(2019, 12)));
        assertThat(p.source().affected()).hasSize(1);
        assertThat(p.legacyMonths()).isEmpty();
    }

    @Test
    void p2LegacyManualPayloadsUseAffectedMonthsForAnyDescription() {
        ClassificationInputReader.Parsed created = parse("""
                {"trigger":"MANUAL_CREATED","transaction_ids":[1],"affected":[{"category":"Groceries","date":"2019-09-28"}]}""");
        assertThat(created.source().legacy()).isTrue();
        assertThat(created.legacyMonths()).containsExactly(YearMonth.of(2019, 9));
        ClassificationInputReader.Parsed updated = parse("""
                {"trigger":"MANUAL_UPDATED","transaction_ids":[1],"affected":[{"category":"A","date":"2019-01-02"},
                 {"category":"B","date":"2019-03-04"}]}""");
        assertThat(updated.legacyMonths()).containsExactly(YearMonth.of(2019, 1), YearMonth.of(2019, 3));
        // 변경 전이 지출이 아니었던 P2 수정(affected 비어 있음)은 변경 전 영향이 없다 — 지금 거래 값만 쓴다
        assertThat(parse("{\"trigger\":\"MANUAL_UPDATED\",\"transaction_ids\":[1],\"affected\":[]}").legacyMonths())
                .isEmpty();
    }

    @Test
    void p3CsvPayloadIsReadAsIs() {
        ClassificationInputReader.Parsed p = parse("""
                {"trigger":"CSV_IMPORTED","import_id":7,"inserted_count":3,"coverage_expanded":true,
                 "period_start":"2019-05-01","period_end":"2019-05-31","transaction_ids":[9],
                 "affected":[{"category":"Shopping","date":"2019-05-03"}]}""");
        assertThat(p.source().importId()).isEqualTo(7);
        assertThat(p.source().csv()).containsEntry("inserted_count", 3L).containsEntry("coverage_expanded", true)
                .containsEntry("period_end", "2019-05-31");
        assertThat(p.source().legacy()).isFalse();
        assertThat(p.source().transactionIds()).containsExactly(9L);
    }

    @Test
    void corruptPayloadsAreRejectedNotSilentlyAccepted() {
        String[] bad = {
                "[]",
                "{}",
                "{\"trigger\":\"WHAT\",\"affected\":[]}",
                "{\"trigger\":\"MANUAL_CREATED\",\"affected\":[]}",                                    // transaction_ids 없음
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[1]}",                            // affected 없음
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[0],\"affected\":[]}",
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[\"1\"],\"affected\":[]}",
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[1],\"affected\":[{\"category\":\"A\",\"date\":\"2019/01/01\"}]}",
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[1],\"affected\":[],\"classification_affected\":{}}",
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[1],\"affected\":[],\"classification_affected\":[{\"date\":\"2019-01-01\"}]}",
                "{\"trigger\":\"MANUAL_DELETED\",\"transaction_ids\":[1],\"affected\":[]}",               // 5-4부터 필수
                "{\"trigger\":\"CSV_IMPORTED\",\"affected\":[]}",
                "{\"trigger\":\"CSV_IMPORTED\",\"import_id\":1,\"affected\":[],\"inserted_count\":\"3\"}",
        };
        for (String s : bad) {
            assertThatThrownBy(() -> parse(s)).as(s).isInstanceOf(ClassificationInputReader.InvalidPayloadException.class);
        }
    }
}
