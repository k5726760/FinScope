package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** SAFETY_BATCH 페이로드 계약 (P5 5-8 M8). 기존 trigger의 검증은 {@code ForecastUnitTest.payloadContractPerTrigger}가 그대로 본다 */
class SafetyBatchPayloadUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ForecastInputReader READER = new ForecastInputReader(null, null);
    private static final String OK = """
            {"trigger":"SAFETY_BATCH","reason":"SNAPSHOT_AGED","target_month":"2019-10","as_of_date":"2019-10-15",
             "ledger_version":3,"analysis_version":1,"profile_version":0,"_relay":{}}""";

    @Test
    void validSafetyBatchPayloadsAreAcceptedAsDiagnosticsOnly() {
        ForecastInput.Source s = READER.parse(JSON.readTree(OK));
        assertThat(s.trigger()).isEqualTo("SAFETY_BATCH");
        assertThat(s.sourceEventId()).isNull();
        assertThat(s.diagnostics()).containsEntry("reason", "SNAPSHOT_AGED").containsEntry("target_month", "2019-10")
                .containsEntry("as_of_date", "2019-10-15").containsEntry("ledger_version", 3L)
                .containsEntry("analysis_version", 1L).containsEntry("profile_version", 0L);
        for (String reason : ForecastInputReader.SAFETY_REASONS) {
            assertThat(READER.parse(JSON.readTree(OK.replace("SNAPSHOT_AGED", reason))).diagnostics())
                    .containsEntry("reason", reason);
        }
    }

    @Test
    void malformedSafetyBatchPayloadsAreRejectedWithoutEchoingValues() {
        String[] bad = {
            OK.replace("\"reason\":\"SNAPSHOT_AGED\",", ""),
            OK.replace("SNAPSHOT_AGED", "WHAT"),
            OK.replace("\"target_month\":\"2019-10\",", ""),
            OK.replace("\"2019-10\"", "\"2019-1\""),
            OK.replace("\"2019-10\"", "\"2019-13\""),
            OK.replace("\"2019-10-15\"", "\"2019-11-01\""),        // 대상 월 밖
            OK.replace("\"2019-10-15\"", "\"2019-10-32\""),
            OK.replace("\"ledger_version\":3,", ""),
            OK.replace("\"analysis_version\":1", "\"analysis_version\":-1"),
            OK.replace("\"profile_version\":0", "\"profile_version\":\"0\""),
            OK.replace("\"reason\":\"SNAPSHOT_AGED\"", "\"reason\":7")};
        for (String s : bad) {
            assertThatThrownBy(() -> READER.parse(JSON.readTree(s))).as(s)
                    .isInstanceOf(ForecastInputReader.InvalidPayloadException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("WHAT", "2019-13", "2019-10-32"));
        }
    }
}
