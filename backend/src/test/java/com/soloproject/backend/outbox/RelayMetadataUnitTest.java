package com.soloproject.backend.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link RelayMetadata}: 기본값, 검증, 승계 규칙, 업무 페이로드 보존 (P5 Q6·K7) */
class RelayMetadataUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID C = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    private static JsonNode json(String s) {
        return JSON.readTree(s);
    }

    private static RelayMetadata parse(String s) {
        return RelayMetadata.parse(json(s), 5);
    }

    @Test
    void p2AndP3PayloadsWithoutMetadataDefaultToZero() {
        RelayMetadata m = parse("{\"trigger\":\"MANUAL_CREATED\",\"transaction_ids\":[1],\"affected\":[]}");
        assertThat(m).isEqualTo(RelayMetadata.NONE);
        assertThat(m.rescheduleCount()).isZero();
        assertThat(parse("{\"trigger\":\"CSV_IMPORTED\",\"import_id\":7}").toMap()).isNull();
    }

    @Test
    void parsesAllFields() {
        RelayMetadata m = parse("{\"x\":1,\"_relay\":{\"reschedule_count\":5,\"rescheduled_from\":\"" + A
                + "\",\"parent_event_id\":\"" + B + "\",\"recovery\":{\"root_dead_event_id\":\"" + C
                + "\",\"recovery_of\":\"" + A + "\",\"attempt\":3}}}");
        assertThat(m.rescheduleCount()).isEqualTo(5);
        assertThat(m.rescheduledFrom()).isEqualTo(A);
        assertThat(m.parentEventId()).isEqualTo(B);
        assertThat(m.recovery()).isEqualTo(new RelayMetadata.Recovery(C, A, 3));
    }

    @Test
    void invalidMetadataIsRejected() {
        String[] bad = {
                "[]",
                "{\"_relay\":null}",
                "{\"_relay\":\"x\"}",
                "{\"_relay\":{\"reschedule_count\":-1}}",
                "{\"_relay\":{\"reschedule_count\":6}}",
                "{\"_relay\":{\"reschedule_count\":1.5}}",
                "{\"_relay\":{\"reschedule_count\":\"1\"}}",
                "{\"_relay\":{\"reschedule_count\":99999999999}}",
                "{\"_relay\":{\"rescheduled_from\":\"not-a-uuid\"}}",
                "{\"_relay\":{\"parent_event_id\":7}}",
                "{\"_relay\":{\"recovery\":[]}}",
                "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"" + A + "\",\"recovery_of\":\"" + B + "\"}}}",
                "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"" + A + "\",\"recovery_of\":\"" + B + "\",\"attempt\":0}}}",
                "{\"_relay\":{\"recovery\":{\"root_dead_event_id\":\"" + A + "\",\"recovery_of\":\"" + B + "\",\"attempt\":4}}}",
                "{\"_relay\":{\"recovery\":{\"recovery_of\":\"" + B + "\",\"attempt\":1}}}",
        };
        for (String s : bad) {
            assertThatThrownBy(() -> parse(s)).as(s).isInstanceOf(RelayMetadata.InvalidException.class);
        }
    }

    @Test
    void rescheduleIncrementsAndKeepsLineageWhileNextStageResetsCount() {
        RelayMetadata.Recovery rec = new RelayMetadata.Recovery(C, A, 2);
        RelayMetadata m = new RelayMetadata(2, A, B, rec);

        RelayMetadata again = m.forReschedule(C);
        assertThat(again).isEqualTo(new RelayMetadata(3, C, B, rec));

        RelayMetadata next = m.forNextStage(C);
        assertThat(next).isEqualTo(new RelayMetadata(0, null, C, rec));
        assertThat(next.toMap()).doesNotContainKey("reschedule_count").containsEntry("parent_event_id", C.toString());
    }

    @Test
    void mergeKeepsBusinessPayloadAndReplacesOnlyTheReservedKey() {
        JsonNode payload = json("{\"trigger\":\"MANUAL_UPDATED\",\"transaction_ids\":[3,1],\"affected\":[{\"category\":\"Groceries\",\"date\":\"2019-09-01\"}],"
                + "\"nullable\":null,\"_relay\":{\"reschedule_count\":1}}");
        Map<String, Object> merged = RelayMetadata.parse(payload, 5).forReschedule(A).merge(payload);
        JsonNode back = JSON.valueToTree(merged);

        assertThat(back.get("trigger").asString()).isEqualTo("MANUAL_UPDATED");
        assertThat(back.get("transaction_ids").toString()).isEqualTo("[3,1]");
        assertThat(back.get("affected").toString()).isEqualTo("[{\"category\":\"Groceries\",\"date\":\"2019-09-01\"}]");
        assertThat(back.has("nullable")).isTrue();
        assertThat(back.get("_relay").get("reschedule_count").intValue()).isEqualTo(2);
        assertThat(back.get("_relay").get("rescheduled_from").asString()).isEqualTo(A.toString());
        assertThat(RelayMetadata.businessFields(payload)).doesNotContainKey("_relay").hasSize(4);
    }

    @Test
    void nextEventPayloadMustNotUseTheReservedKey() {
        assertThatThrownBy(() -> new StageOutcome.NextEvent(OutboxEventType.AnomalyCheckRequested, "T", 1,
                Map.of("_relay", Map.of()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StageOutcome.Skipped("lower case")).isInstanceOf(IllegalArgumentException.class);
    }
}
