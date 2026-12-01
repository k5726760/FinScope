package com.soloproject.backend.analysis.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxEventType;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.profile.dto.ProfileRequest;

/**
 * 프로필 최초 등록·기준일 변경 트랜잭션의 기존 이상 지출 알림 보강 (P5 5-6 F8·F10). Python 예측과 독립이고, 프로필 저장과 원자적이며,
 * 끝나지 않은 분석 단계가 있으면 하지 않는다. 기존 프로필 API의 버전·동일값·이벤트 규칙은 ProfileApiIntegrationTest가 그대로 검증한다.
 */
class ProfileAlertBackfillIntegrationTest extends ForecastTestSupport {

    private static ProfileRequest request(String asOf, long pay) {
        return new ProfileRequest(1_000_000L, LocalDate.parse(asOf), "MONTHLY", pay, 25, null, 0L);
    }

    private List<Long> anomalyAlerts(long u) {
        return jdbcTemplate.queryForList("SELECT transaction_id FROM alerts WHERE user_id = ? "
                + "AND alert_type = 'ANOMALY_DETECTED' ORDER BY transaction_id", Long.class, u);
    }

    @Test
    void creationBackfillsCurrentAnomaliesInTheWindowAtomicallyWithoutHttp() {
        clock.set(java.time.Instant.parse("2019-10-20T03:00:00Z"));
        long u = user("p1@example.com");
        long in = row(u, "2019-10-05", "Party", 90_000, "VARIABLE", true);     // [10-04, 10-10]
        long edge = row(u, "2019-10-04", "Party", 90_000, "VARIABLE", true);
        long out = row(u, "2019-10-03", "Party", 90_000, "VARIABLE", true);
        long normal = row(u, "2019-10-06", "Food", 1_000, "VARIABLE", false);
        ProfileService.Result r = profileService.put(u, request("2019-10-10", 3_000_000L), null);
        assertThat(r.created()).isTrue();
        assertThat(anomalyAlerts(u)).containsExactly(Math.min(in, edge), Math.max(in, edge)).doesNotContain(out, normal);
        assertThat(server.getAllServeEvents()).isEmpty();
        Map<String, Object> a = jdbcTemplate.queryForMap("SELECT message, alert_date::text AS d, created_at FROM alerts "
                + "WHERE transaction_id = ?", in);
        assertThat(a.get("d")).isEqualTo("2019-10-05");
        assertThat((String) a.get("message")).startsWith("이상 지출이 감지되었습니다: ");
        assertThat(count("SELECT count(*)::int FROM outbox_events WHERE event_type = 'ForecastRequested'")).isEqualTo(1);

        // Python 장애로 FORECAST가 실패해도 이미 만든 알림은 남는다 (관측 기간이 있어 실제로 HTTP를 보낸다)
        coverage(u, "2019-07-01", "2019-09-30");
        FORECASTER.failCalls = Set.of(1, 2);
        relay().runOnce();
        assertThat(FORECASTER.calls.get()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM outbox_events WHERE event_type = 'ForecastRequested'",
                String.class)).isEqualTo("PENDING");
        assertThat(anomalyAlerts(u)).hasSize(2);
    }

    @Test
    void pendingAnalysisBlocksTheBackfillAndAsOfChangesBackfillButAmountOnlyChangesDoNot() {
        clock.set(java.time.Instant.parse("2019-10-20T03:00:00Z"));
        long u = user("p2@example.com");
        long first = row(u, "2019-10-05", "Party", 90_000, "VARIABLE", true);
        tx.execute(s -> recorder.record(u, "TRANSACTION", u, OutboxEventType.AnomalyCheckRequested, Map.of()));
        profileService.put(u, request("2019-10-10", 3_000_000L), null);
        assertThat(anomalyAlerts(u)).isEmpty();                      // 오래된 판정일 수 있어 보강하지 않는다
        jdbcTemplate.update("UPDATE outbox_events SET status = 'PUBLISHED' WHERE event_type = 'AnomalyCheckRequested'");

        long second = row(u, "2019-10-07", "Party", 90_000, "VARIABLE", true);
        profileService.put(u, request("2019-10-10", 3_100_000L), 0L);   // 금액만: 기준일 그대로 → 보강 없음
        assertThat(anomalyAlerts(u)).isEmpty();

        long later = row(u, "2019-10-14", "Party", 90_000, "VARIABLE", true);
        profileService.put(u, request("2019-10-15", 3_100_000L), 1L);   // 기준일 변경 → [10-09, 10-15]
        assertThat(anomalyAlerts(u)).containsExactly(later);
        profileService.put(u, request("2019-10-08", 3_100_000L), 2L);   // 과거로 변경 → [10-02, 10-08]
        assertThat(anomalyAlerts(u)).containsExactlyInAnyOrder(first, second, later);   // 기존 알림은 그대로
    }

    @Test
    void aRolledBackProfileTransactionLeavesNoBackfilledAlert() {
        clock.set(java.time.Instant.parse("2019-10-20T03:00:00Z"));
        long u = user("p3@example.com");
        row(u, "2019-10-05", "Party", 90_000, "VARIABLE", true);
        tx.executeWithoutResult(s -> {
            profileService.put(u, request("2019-10-10", 3_000_000L), null);
            assertThat(anomalyAlerts(u)).hasSize(1);
            s.setRollbackOnly();                                     // 프로필 저장이 실패한 경우와 같다
        });
        assertThat(anomalyAlerts(u)).isEmpty();
        assertThat(count("SELECT count(*)::int FROM financial_profiles WHERE user_id = ?", u)).isZero();
        assertThat(count("SELECT count(*)::int FROM outbox_events")).isZero();
    }
}
