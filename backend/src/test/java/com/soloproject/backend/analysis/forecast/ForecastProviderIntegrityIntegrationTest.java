package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * ForecastProvider의 분석 정합성 표시 (P5 5-8 N3). 결과를 막지 않고 표시만 하며, 값은 마지막 일관된 읽기(재확인 또는 폴백 읽기)에서
 * 정한다. 정합성 변화는 D10 DATA_CHANGED를 만들지 않는다. 기존 5-7 계약(D9·D10·조회 부작용 없음)은 기존 테스트가 그대로 본다.
 */
class ForecastProviderIntegrityIntegrationTest extends ForecastProviderTestSupport {

    private UUID dead(long u, String type) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    retry_count, last_error) VALUES (?, 'TRANSACTION', 1, ?, ?, '{"trigger":"MANUAL_CREATED"}', 'DEAD', 5,
                    'SERVER_ERROR:500')""", id, u, type);
        return id;
    }

    private void completedRow(long u, UUID root) {
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    attempt, status, failed_at, failed_at_source, forecast_result, root_recovered_at, completed_at,
                    created_at, updated_at)
                VALUES (?, ?, 'ClassificationRequested', 'ForecastRequested', ?, 1, 'COMPLETED', now(), 'RECORDED',
                    'SAVED', now(), now(), now(), now())""", root, u, root);
    }

    private long user(String email, boolean data) {
        long u = user(email);
        profile(u, "2019-10-15");
        coverage(u, "2019-07-01", "2019-09-30");
        if (data) {
            row(u, "2019-08-10", "Food", 12_345, "VARIABLE", false);
        }
        return u;
    }

    @Test
    void unresolvedAnalysisIsFlaggedButNotBlockedAndRecoveredDeadsAreNotHeldAgainstTheUser() {
        long u = user("i1@example.com", true);
        ForecastView ok = available(provider().forecast(u));
        assertThat(ok.analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.OK);
        assertThat(ok.forecastRefreshFailed()).isFalse();

        UUID d = dead(u, "AnomalyCheckRequested");                                       // 아직 스윕되지 않은 분석 DEAD
        ForecastView unresolved = available(provider().forecast(u));
        assertThat(unresolved.source()).isEqualTo(ForecastSource.ANALYTICS);              // 차단하지 않는다
        assertThat(unresolved.analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.UNRESOLVED);
        assertThat(unresolved.versionsMatchCurrent()).isTrue();                          // 버전 플래그와 별개

        completedRow(u, d);                                                              // 복구 완료된 과거 DEAD
        assertThat(available(provider().forecast(u)).analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.OK);

        dead(u, "ForecastRequested");                                                    // FORECAST만 실패
        ForecastView f = available(provider().forecast(u));
        assertThat(f.analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.OK);
        assertThat(f.forecastRefreshFailed()).isTrue();

        openCircuit(client);                                                             // 폴백 읽기에서도 같은 판정
        ForecastView fb = available(provider().forecast(u));
        assertThat(fb.source()).isEqualTo(ForecastSource.SIMPLE_AVERAGE);
        assertThat(fb.forecastRefreshFailed()).isTrue();
    }

    @Test
    void anIntegrityChangeDuringTheCallUsesTheFinalReadAndIsNotADataChange() {
        long u = user("i2@example.com", true);
        FORECASTER.beforeRespond = n -> dead(u, "ClassificationRequested");
        String before = dump();
        ForecastView v = available(provider().forecast(u));
        assertThat(FORECASTER.calls.get()).isEqualTo(1);                                 // 재계산 없음
        assertThat(v.analysisIntegrity()).isEqualTo(ForecastView.AnalysisIntegrity.UNRESOLVED);
        assertThat(v.analysisPending()).isFalse();
        assertThat(dump().replaceAll("(?s)outbox_events\\[.*?\\]\\n", "")).isEqualTo(
                before.replaceAll("(?s)outbox_events\\[.*?\\]\\n", ""));                 // 조회는 쓰지 않는다 (테스트가 넣은 DEAD 제외)
    }
}
