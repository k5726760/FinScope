package com.soloproject.backend.analysis.anomaly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.analysis.anomaly.AnomalyInput.Key;
import com.soloproject.backend.analysis.anomaly.AnomalyInput.Source;

import tools.jackson.databind.json.JsonMapper;

/** ANOMALY 페이로드 해석 (DB 없음): CLASSIFIED(수동·CSV), USER_OVERRIDE, 레거시 MANUAL_DELETED, 손상된 페이로드 */
class AnomalyPayloadUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AnomalyInputReader READER = new AnomalyInputReader(null);
    private static final String UUID1 = "0b8f6c2e-1c1d-4d3e-9f00-5a2b3c4d5e6f";

    private static Source parse(String json) {
        return READER.parse(JSON.readTree(json)).source();
    }

    @Test
    void classifiedCsvPayloadKeepsImportInfoAndDiagnosticVersion() {
        Source s = parse("""
                {"trigger":"CLASSIFIED","source_trigger":"CSV_IMPORTED","source_event_id":"%s","transaction_ids":[9,9,3],
                 "affected":[{"category":"Shopping","date":"2019-05-03"},{"category":"Shopping","date":"2019-05-03"}],
                 "import_id":7,"inserted_count":3,"coverage_expanded":true,"period_start":"2019-05-01",
                 "period_end":"2019-05-31","classified_ledger_version":12,"_relay":{"parent_event_id":"%s"}}"""
                .formatted(UUID1, UUID1));
        assertThat(s.trigger()).isEqualTo("CLASSIFIED");
        assertThat(s.sourceTrigger()).isEqualTo("CSV_IMPORTED");
        assertThat(s.sourceEventId()).isEqualTo(UUID1);
        assertThat(s.transactionIds()).containsExactly(9L, 3L);   // 중복 제거
        assertThat(s.affected()).containsExactly(new Key("Shopping", LocalDate.parse("2019-05-03")));
        assertThat(s.importId()).isEqualTo(7L);
        assertThat(s.csv()).containsEntry("coverage_expanded", true).containsEntry("period_end", "2019-05-31")
                .containsEntry("inserted_count", 3L);
        assertThat(s.classifiedLedgerVersion()).isEqualTo(12L);
    }

    @Test
    void userOverrideAndLegacyManualDeleteAreValid() {
        Source o = parse("""
                {"trigger":"USER_OVERRIDE","transaction_ids":[5],"affected":[{"category":"Gym","date":"2019-09-05"}]}""");
        assertThat(o.sourceTrigger()).isEqualTo("USER_OVERRIDE");
        assertThat(o.sourceEventId()).isNull();
        assertThat(o.importId()).isNull();
        Source legacy = parse("""
                {"trigger":"MANUAL_DELETED","transaction_ids":[5],"affected":[{"category":"Music","date":"2019-09-01"}]}""");
        assertThat(legacy.trigger()).isEqualTo("MANUAL_DELETED");
        assertThat(legacy.affected()).hasSize(1);
        Source manual = parse("""
                {"trigger":"CLASSIFIED","source_trigger":"MANUAL_UPDATED","source_event_id":"%s","transaction_ids":[1],
                 "affected":[]}""".formatted(UUID1));
        assertThat(manual.importId()).isNull();
        assertThat(manual.csv()).isEmpty();
    }

    @Test
    void corruptPayloadsAreRejectedWithFixedRulesOnly() {
        String[] bad = {
                "[]", "{}",
                "{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[],\"affected\":[]}",           // CLASSIFY trigger
                "{\"trigger\":\"USER_OVERRIDE\",\"affected\":[]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[1]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[0],\"affected\":[]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[\"1\"],\"affected\":[]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[1],\"affected\":[{\"category\":\"\",\"date\":\"2019-01-01\"}]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[1],\"affected\":[{\"category\":\"A\",\"date\":\"2019/01/01\"}]}",
                "{\"trigger\":\"USER_OVERRIDE\",\"transaction_ids\":[1],\"affected\":[{\"category\":\"A\",\"date\":\"2019-02-30\"}]}",
                "{\"trigger\":\"CLASSIFIED\",\"transaction_ids\":[],\"affected\":[],\"source_event_id\":\"" + UUID1 + "\"}",
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"USER_OVERRIDE\",\"source_event_id\":\"" + UUID1
                        + "\",\"transaction_ids\":[],\"affected\":[]}",
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"MANUAL_CREATED\",\"source_event_id\":\"x\","
                        + "\"transaction_ids\":[],\"affected\":[]}",
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"CSV_IMPORTED\",\"source_event_id\":\"" + UUID1
                        + "\",\"transaction_ids\":[],\"affected\":[]}",                                   // import_id 없음
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"MANUAL_CREATED\",\"source_event_id\":\"" + UUID1
                        + "\",\"transaction_ids\":[],\"affected\":[],\"import_id\":3}",                  // 수동인데 import
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"CSV_IMPORTED\",\"source_event_id\":\"" + UUID1
                        + "\",\"transaction_ids\":[],\"affected\":[],\"import_id\":3,\"coverage_expanded\":\"yes\"}",
                "{\"trigger\":\"CLASSIFIED\",\"source_trigger\":\"MANUAL_CREATED\",\"source_event_id\":\"" + UUID1
                        + "\",\"transaction_ids\":[],\"affected\":[],\"classified_ledger_version\":-1}",
        };
        for (String s : bad) {
            assertThatThrownBy(() -> parse(s)).as(s).isInstanceOf(AnomalyInputReader.InvalidPayloadException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("2019/01/01", "WHAT", "yes"));
        }
    }
}
