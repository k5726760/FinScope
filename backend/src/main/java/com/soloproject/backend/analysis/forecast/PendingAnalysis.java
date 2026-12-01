package com.soloproject.backend.analysis.forecast;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 같은 사용자의 아직 끝나지 않은 분석 단계가 있는가 (P5 5-6 F4, SPEC §3.0 보강안).
 * <ul>
 *   <li>대상: {@code ClassificationRequested}·{@code AnomalyCheckRequested}, 상태 {@code PENDING}·{@code PROCESSING}
 *       ({@code next_retry_at}이 미래여도 포함). FORECAST 이벤트는 보지 않는다.</li>
 *   <li>DEAD는 포함하지 않는다: DEAD를 차단 조건으로 쓰면 복구 전까지 예측이 영원히 막힌다. 그래서 미해결 DEAD가 있으면
 *       최신 예측이 그 분석 결과를 반영한다고 보장하지 않으며, 이미 복구된 DEAD와 미해결 DEAD를 지금 구조로는 구분할 수
 *       없다(5-8 복구 계보에서 보강).</li>
 *   <li>건너뛰어도 되는 근거: 대기 중인 분석 파이프라인은 끝에서 반드시 {@code ForecastRequested}를 기록한다(불변 조건).</li>
 * </ul>
 * apply·프로필 트랜잭션에서는 users 잠금을 잡은 뒤 부른다. 분석 이벤트를 새로 만드는 모든 경로가 users를
 * {@code FOR NO KEY UPDATE}로 먼저 잠그므로, {@code FOR SHARE}를 쥔 동안 결과가 바뀌지 않는다.
 */
@Component
public class PendingAnalysis {

    private final JdbcTemplate jdbc;

    public PendingAnalysis(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean exists(long userId) {
        Boolean b = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM outbox_events
                                WHERE user_id = ? AND event_type IN ('ClassificationRequested', 'AnomalyCheckRequested')
                                  AND status IN ('PENDING', 'PROCESSING'))""", Boolean.class, userId);
        return Boolean.TRUE.equals(b);
    }
}
