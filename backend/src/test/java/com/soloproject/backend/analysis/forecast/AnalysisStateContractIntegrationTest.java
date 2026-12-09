package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soloproject.backend.recovery.AnalysisIntegrityReader;
import com.soloproject.backend.recovery.AnalysisIntegrityReader.State;
import com.soloproject.backend.support.PostgresIntegrationTest;

/**
 * P6-6b: V6 인덱스가 있는 스키마에서 분석 대기({@link PendingAnalysis})와 분석 정합성 세 값({@link AnalysisIntegrityReader.State}:
 * {@code analysisUnresolved}·{@code forecastRefreshFailed}·{@code forecastRecoveryOpen})을 상태별로 하나씩 명시적으로 확인한다.
 * P6-6a 비교 측정의 지문은 세 값 중 하나만 담았으므로, 여기서는 기대값을 클래스 Javadoc의 정의(AnalysisIntegrityReader)에서
 * 독립적으로 정해 세 값을 각각 단정한다. 다른 사용자의 상태가 섞이지 않는지도 본다.
 */
class AnalysisStateContractIntegrationTest extends PostgresIntegrationTest {

    @Autowired private PendingAnalysis pending;
    @Autowired private AnalysisIntegrityReader integrity;

    private long me;
    private long other;

    @BeforeEach
    void users() {
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_outbox_user_pending'",
                Integer.class)).isOne();   // V6가 적용된 스키마에서 확인한다
        me = user("me@example.com");
        other = user("other@example.com");
    }

    private long user(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO users (email, password_hash, role) VALUES (?, 'x', 'ROLE_USER') RETURNING id", Long.class, email);
    }

    /** status: PENDING·PENDING_FUTURE·PROCESSING·PUBLISHED·DEAD */
    private UUID event(long user, String type, String status) {
        UUID id = UUID.randomUUID();
        String st = status.equals("PENDING_FUTURE") ? "PENDING" : status;
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status,
                    next_retry_at, claim_token, locked_until, published_at, retry_count, last_error, dead_at)
                VALUES (?, 'TRANSACTION', 1, ?, ?, '{"trigger":"MANUAL_CREATED"}', ?,
                    now() + CASE WHEN ? THEN interval '1 hour' ELSE interval '0' END,
                    CASE WHEN ? = 'PROCESSING' THEN gen_random_uuid() END,
                    CASE WHEN ? = 'PROCESSING' THEN now() + interval '2 minutes' END,
                    CASE WHEN ? = 'PUBLISHED' THEN now() END,
                    CASE WHEN ? = 'DEAD' THEN 5 ELSE 0 END, CASE WHEN ? = 'DEAD' THEN 'SERVER_ERROR:500' END,
                    CASE WHEN ? = 'DEAD' THEN now() END)""",
                id, user, type, st, status.equals("PENDING_FUTURE"), st, st, st, st, st, st);
        return id;
    }

    /** root(DEAD 이벤트)에 연결된 복구 행. stage = 현재 단계, active = IN_PROGRESS의 활성 이벤트 */
    private void recovery(long user, UUID root, String rootStage, String stage, String status, int forecastRequests,
                          UUID active) {
        jdbcTemplate.update("""
                INSERT INTO outbox_recoveries (root_event_id, user_id, root_stage, current_stage, current_dead_event_id,
                    active_event_id, attempt, forecast_requests, status, failed_at, failed_at_source, next_attempt_at,
                    hold_reason, root_recovered_at, forecast_result, awaiting_since, await_ledger_version,
                    await_analysis_version, await_profile_version, completed_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?,
                    CASE WHEN ? IN ('IN_PROGRESS', 'AWAITING_FORECAST') THEN 1 WHEN ? = 'EXHAUSTED' THEN 3 ELSE 0 END, ?,
                    ?, now(), 'RECORDED',
                    CASE WHEN ? IN ('WAITING', 'AWAITING_FORECAST') THEN now() + interval '10 minutes' END,
                    CASE WHEN ? IN ('MANUAL', 'EXHAUSTED') THEN 'TEST_HOLD' END,
                    CASE WHEN ? = 'COMPLETED' THEN now() END, CASE WHEN ? = 'COMPLETED' THEN 'SAVED' END,
                    CASE WHEN ? = 'AWAITING_FORECAST' THEN now() END,
                    CASE WHEN ? = 'AWAITING_FORECAST' THEN 0 END, CASE WHEN ? = 'AWAITING_FORECAST' THEN 0 END,
                    CASE WHEN ? = 'AWAITING_FORECAST' THEN 0 END,
                    CASE WHEN ? = 'COMPLETED' THEN now() END, now(), now())""",
                root, user, rootStage, stage, root, active, status, status, forecastRequests, status, status, status, status,
                status, status, status, status, status, status);
    }

    private void assertState(long user, boolean waiting, boolean analysisUnresolved, boolean forecastRefreshFailed,
                             boolean forecastRecoveryOpen) {
        assertThat(pending.exists(user)).as("pending").isEqualTo(waiting);
        State s = integrity.state(user);
        assertThat(s.analysisUnresolved()).as("analysisUnresolved").isEqualTo(analysisUnresolved);
        assertThat(s.forecastRefreshFailed()).as("forecastRefreshFailed").isEqualTo(forecastRefreshFailed);
        assertThat(s.forecastRecoveryOpen()).as("forecastRecoveryOpen").isEqualTo(forecastRecoveryOpen);
    }

    @Test
    void cleanUserHasNoWaitingAndAllThreeValuesFalse() {
        event(me, "ClassificationRequested", "PUBLISHED");
        event(me, "ForecastRequested", "PUBLISHED");
        assertState(me, false, false, false, false);
    }

    @Test
    void pendingProcessingAndFutureRetryAnalysisEventsAreWaitingButNotUnresolved() {
        UUID p = event(me, "ClassificationRequested", "PENDING");
        assertState(me, true, false, false, false);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = ?", p);
        UUID q = event(me, "AnomalyCheckRequested", "PROCESSING");
        assertState(me, true, false, false, false);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = ?", q);
        event(me, "ClassificationRequested", "PENDING_FUTURE");   // next_retry_at이 미래여도 대기
        assertState(me, true, false, false, false);
    }

    @Test
    void forecastEventsDoNotCountAsAnalysisWaiting() {
        event(me, "ForecastRequested", "PENDING");
        event(me, "ForecastRequested", "PROCESSING");
        assertState(me, false, false, false, false);
    }

    @Test
    void unlinkedDeadAnalysisEventIsUnresolvedButDoesNotBlockAsWaiting() {
        event(me, "ClassificationRequested", "DEAD");
        assertState(me, false, true, false, false);
    }

    @Test
    void deadAnalysisEventWithCompletedRecoveryIsResolved() {
        UUID root = event(me, "ClassificationRequested", "DEAD");
        recovery(me, root, "ClassificationRequested", "ClassificationRequested", "COMPLETED", 0, null);
        assertState(me, false, false, false, false);
    }

    @Test
    void openAnalysisRecoveryStatesAreUnresolved() {
        for (String status : new String[] {"WAITING", "MANUAL", "EXHAUSTED"}) {
            UUID root = event(me, "AnomalyCheckRequested", "DEAD");
            recovery(me, root, "AnomalyCheckRequested", "AnomalyCheckRequested", status, 0, null);
            assertState(me, false, true, false, false);
            jdbcTemplate.update("DELETE FROM outbox_recoveries WHERE root_event_id = ?", root);
            jdbcTemplate.update("DELETE FROM outbox_events WHERE event_id = ?", root);
        }
        // IN_PROGRESS: 활성 이벤트(PENDING 분석 이벤트)가 있으므로 대기이면서 미해결
        UUID root = event(me, "ClassificationRequested", "DEAD");
        UUID active = event(me, "AnomalyCheckRequested", "PENDING");
        recovery(me, root, "ClassificationRequested", "AnomalyCheckRequested", "IN_PROGRESS", 0, active);
        assertState(me, true, true, false, false);
    }

    @Test
    void forecastFailuresSetRefreshFailedAndRecoveryOpen() {
        UUID dead = event(me, "ForecastRequested", "DEAD");   // 미발견 FORECAST DEAD
        assertState(me, false, false, true, true);
        for (String status : new String[] {"WAITING", "MANUAL", "EXHAUSTED"}) {
            jdbcTemplate.update("DELETE FROM outbox_recoveries");
            recovery(me, dead, "ForecastRequested", "ForecastRequested", status, 0, null);
            assertState(me, false, false, true, true);
        }
        jdbcTemplate.update("DELETE FROM outbox_recoveries");
        recovery(me, dead, "ForecastRequested", "ForecastRequested", "COMPLETED", 0, null);
        assertState(me, false, false, false, false);
    }

    @Test
    void awaitingForecastIsOpenAndFailedOnlyAfterTwoRequests() {
        UUID root = event(me, "ClassificationRequested", "DEAD");
        recovery(me, root, "ClassificationRequested", "ForecastRequested", "AWAITING_FORECAST", 1, null);
        assertState(me, false, false, false, true);
        jdbcTemplate.update("UPDATE outbox_recoveries SET forecast_requests = 2 WHERE root_event_id = ?", root);
        assertState(me, false, false, true, true);
    }

    @Test
    void otherUsersStateDoesNotLeakIntoMine() {
        event(other, "ClassificationRequested", "PENDING");
        event(other, "AnomalyCheckRequested", "PROCESSING");
        event(other, "ClassificationRequested", "DEAD");
        event(other, "ForecastRequested", "DEAD");
        UUID root = event(other, "AnomalyCheckRequested", "DEAD");
        recovery(other, root, "AnomalyCheckRequested", "AnomalyCheckRequested", "WAITING", 0, null);
        jdbcTemplate.update("""
                INSERT INTO outbox_events (event_id, aggregate_type, aggregate_id, user_id, event_type, payload, status)
                SELECT gen_random_uuid(), 'TRANSACTION', g, ?, 'ClassificationRequested', '{"trigger":"CSV_IMPORTED"}', 'PENDING'
                  FROM generate_series(1, 2000) g""", other);
        assertState(other, true, true, true, true);
        assertState(me, false, false, false, false);
    }
}
